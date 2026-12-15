#!/usr/bin/env python3
"""M2 冒烟：对真实运行的 Java（:8080）、Python（:8000）和真实的 Embedding / 大模型接口走一遍完整流程。

不要直接运行：用 scripts/smoke-m2.sh，它负责准备独立的数据库、启动三个进程、跑完清理。
只用标准库，不需要装依赖。输出只有步骤结果、耗时和测试文档的问答，不打印任何密钥。

覆盖：登录、建用户和知识库、成员权限、上传（含重复、类型伪装）、入库、流式问答（逐事件到达、
引用、无相关内容、追问带历史）、反馈、消息历史、越权、重新入库、删除文档和知识库、接口文档。
"""

import http.client
import json
import os
import re
import secrets
import sys
import time
import uuid
from pathlib import Path
from urllib.parse import urlparse

BASE = os.environ.get("SMOKE_BASE", "http://127.0.0.1:8080")
AI_BASE = os.environ.get("SMOKE_AI_BASE", "http://127.0.0.1:8000")
ROOT = Path(__file__).resolve().parents[1]

# 虚构的文档：不含任何真实项目的内容。事实（端口、命令）是编出来的，答对就说明确实检索到了它。
MANUAL = """# 烟雾测试系统运维手册

## 1. 基本信息

烟雾测试系统的默认服务端口是 18080。管理控制台的访问路径是 /console。

## 2. 重启

需要重启服务时，在服务器上执行命令 smokectl restart。重启大约需要 30 秒，期间服务不可用。

## 3. 日志

日志文件位于 /var/log/smoke/app.log，默认保留 7 天。
""".encode()

results: list[tuple[str, bool, str]] = []


def check(name: str, ok: bool, detail: str = "") -> bool:
    results.append((name, bool(ok), detail))
    print(f"  [{'通过' if ok else '失败'}] {name}" + (f"  {detail}" if detail else ""), flush=True)
    return bool(ok)


def read_dotenv() -> dict[str, str]:
    values: dict[str, str] = {}
    path = ROOT / ".env"
    if not path.exists():
        return values
    for line in path.read_text(encoding="utf-8").splitlines():
        match = re.match(r"\s*([A-Za-z_][A-Za-z0-9_]*)=(.*)$", line)
        if match:
            values[match.group(1)] = re.sub(r"\s+#.*$", "", match.group(2)).strip()
    return values


# ---------------------------------------------------------------- HTTP


def request(method, base, path, *, token=None, body=None, raw=None, content_type=None):
    url = urlparse(base)
    conn = http.client.HTTPConnection(url.hostname, url.port, timeout=60)
    headers = {}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    payload = None
    if body is not None:
        payload = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    elif raw is not None:
        payload = raw
        headers["Content-Type"] = content_type
    conn.request(method, path, body=payload, headers=headers)
    response = conn.getresponse()
    data = response.read()
    conn.close()
    try:
        parsed = json.loads(data) if data else None
    except json.JSONDecodeError:
        parsed = None
    return response.status, parsed, dict(response.getheaders())


def api(method, path, **kw):
    status, body, headers = request(method, BASE, path, **kw)
    return status, body, headers


def code_of(body) -> int | None:
    return body.get("code") if isinstance(body, dict) else None


def multipart(field, filename, data):
    boundary = uuid.uuid4().hex
    head = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"{field}\"; "
        f"filename=\"{filename}\"\r\nContent-Type: application/octet-stream\r\n\r\n"
    ).encode()
    return head + data + f"\r\n--{boundary}--\r\n".encode(), f"multipart/form-data; boundary={boundary}"


def wait_for(url_base, path, label, timeout=90):
    deadline = time.monotonic() + timeout
    headers = {}
    token = os.environ.get("INTERNAL_TOKEN") or read_dotenv().get("INTERNAL_TOKEN")
    if "internal" in path and token:
        headers["X-Internal-Token"] = token
    while time.monotonic() < deadline:
        try:
            url = urlparse(url_base)
            conn = http.client.HTTPConnection(url.hostname, url.port, timeout=3)
            conn.request("GET", path, headers=headers)
            if conn.getresponse().status == 200:
                return True
        except OSError:
            pass
        time.sleep(1)
    print(f"  {label} 在 {timeout} 秒内没有就绪", file=sys.stderr)
    return False


# ---------------------------------------------------------------- SSE


def chat_stream(token, conversation, query):
    """发起提问并读完整个 SSE，记录每个事件到达的时间。返回 (HTTP 状态, 事件列表, 响应头到达耗时)。"""
    url = urlparse(BASE)
    conn = http.client.HTTPConnection(url.hostname, url.port, timeout=120)
    started = time.monotonic()
    conn.request(
        "POST",
        f"/api/v1/conversations/{conversation}/chat",
        body=json.dumps({"query": query}).encode(),
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
        },
    )
    response = conn.getresponse()
    headers_after = time.monotonic() - started
    if response.status != 200 or "text/event-stream" not in (response.getheader("Content-Type") or ""):
        body = response.read()
        conn.close()
        try:
            return response.status, json.loads(body), headers_after
        except json.JSONDecodeError:
            return response.status, None, headers_after
    events = []
    name, data = None, []
    while True:
        line = response.fp.readline()
        if not line:
            break
        text = line.decode("utf-8").rstrip("\r\n")
        if text == "":
            if data:
                events.append((name or "message", json.loads("\n".join(data)), time.monotonic() - started))
            name, data = None, []
        elif text.startswith("event:"):
            name = text[6:].strip()
        elif text.startswith("data:"):
            data.append(text[5:].lstrip(" "))
    conn.close()
    return 200, events, headers_after


def answer_text(events):
    return "".join(e[1]["text"] for e in events if e[0] == "token")


def ask(token, conversation, query, label):
    status, events, headers_after = chat_stream(token, conversation, query)
    if status != 200 or not isinstance(events, list):
        check(f"{label}：开始流式回答", False, f"HTTP {status} {events}")
        return None
    names = [e[0] for e in events]
    tokens = [e for e in events if e[0] == "token"]
    first = tokens[0][2] if tokens else None
    total = events[-1][2] if events else None
    print(f"      首个事件 {first and round(first, 2)} 秒，整个回答 {total and round(total, 2)} 秒，"
          f"{len(tokens)} 个 token 事件，响应头 {round(headers_after, 3)} 秒", flush=True)
    return events, names, tokens, headers_after


# ---------------------------------------------------------------- 流程


def main() -> int:
    env = {**read_dotenv(), **os.environ}
    admin_user = env.get("ADMIN_USERNAME", "admin")
    admin_password = env.get("ADMIN_PASSWORD", "")
    if not admin_password:
        print("没有 ADMIN_PASSWORD", file=sys.stderr)
        return 2

    print("等待服务就绪…")
    if not (wait_for(BASE, "/actuator/health", "Java") and wait_for(AI_BASE, "/internal/health", "Python")):
        return 2

    print("\n1. 认证与用户")
    status, body, _ = api("POST", "/api/v1/auth/login", body={"username": admin_user, "password": admin_password})
    if not check("管理员登录", status == 200 and code_of(body) == 0, f"HTTP {status}"):
        return 1
    admin = body["data"]["accessToken"]
    status, body, _ = api("GET", "/api/v1/auth/me", token=admin)
    check("当前用户是管理员", body and body["data"]["systemRole"] == "ADMIN")
    status, body, _ = api("POST", "/api/v1/auth/login", body={"username": admin_user, "password": "wrong-password"})
    check("错误密码被拒绝", status == 401 and code_of(body) == 40103)

    passwords = {"smoke_alice": secrets.token_hex(12), "smoke_bob": secrets.token_hex(12)}
    ids = {}
    for name, pw in passwords.items():
        status, body, _ = api(
            "POST", "/api/v1/users", token=admin,
            body={"username": name, "password": pw, "displayName": name, "systemRole": "MEMBER"},
        )
        check(f"创建用户 {name}", status == 200, f"HTTP {status} {code_of(body)}")
        ids[name] = body["data"]["id"]
    tokens = {}
    for name, pw in passwords.items():
        status, body, _ = api("POST", "/api/v1/auth/login", body={"username": name, "password": pw})
        tokens[name] = body["data"]["accessToken"]
    alice, bob = tokens["smoke_alice"], tokens["smoke_bob"]
    status, body, _ = api("GET", "/api/v1/users", token=alice)
    check("普通成员不能管理用户", status == 403 and code_of(body) == 40300)

    print("\n2. 知识库与成员")
    status, body, _ = api("POST", "/api/v1/kbs", token=admin, body={"name": "烟雾测试库", "customerName": "虚构客户"})
    check("管理员创建知识库", status == 200)
    kb = body["data"]["id"]
    status, body, _ = api("POST", "/api/v1/kbs", token=alice, body={"name": "不该成功"})
    check("普通成员不能创建知识库", status == 403)
    status, body, _ = api("POST", f"/api/v1/kbs/{kb}/members", token=admin, body={"userId": ids["smoke_alice"], "role": "VIEWER"})
    check("添加 alice 为 VIEWER", status == 200)
    status, body, _ = api("GET", "/api/v1/kbs", token=alice)
    check("alice 能看到这个库，bob 看不到", status == 200 and [k["id"] for k in body["data"]["items"]] == [kb]
          and api("GET", "/api/v1/kbs", token=bob)[1]["data"]["total"] == 0)

    print("\n3. 上传与入库")
    data, ctype = multipart("file", "烟雾测试手册.md", MANUAL)
    status, body, _ = api("POST", f"/api/v1/kbs/{kb}/documents", token=alice, raw=data, content_type=ctype)
    check("VIEWER 不能上传", status == 403 and code_of(body) == 40301)
    status, body, _ = api("POST", f"/api/v1/kbs/{kb}/documents", token=admin, raw=data, content_type=ctype)
    if not check("管理员上传文档", status == 200 and body["data"]["document"]["status"] == "PENDING", f"HTTP {status} {code_of(body)}"):
        return 1
    doc = body["data"]["document"]["id"]
    status, body, _ = api("POST", f"/api/v1/kbs/{kb}/documents", token=admin, raw=data, content_type=ctype)
    check("同库重复上传被拒绝", status == 409 and code_of(body) == 40901)
    fake, ctype2 = multipart("file", "假的.docx", b"PK\x03\x04 not really a word document")
    status, body, _ = api("POST", f"/api/v1/kbs/{kb}/documents", token=admin, raw=fake, content_type=ctype2)
    check("伪装成 docx 的文件被拒绝", status == 415 and code_of(body) == 41500)

    started = time.monotonic()
    state = None
    while time.monotonic() - started < 180:
        status, body, _ = api("GET", f"/api/v1/documents/{doc}", token=admin)
        state = body["data"]
        if state["status"] in ("READY", "FAILED"):
            break
        time.sleep(1)
    check("文档入库完成（真实 Embedding 接口）", state["status"] == "READY",
          f"{state['status']}，{state['chunkCount']} 个切片，{round(time.monotonic() - started, 1)} 秒 {state.get('errorMsg') or ''}")
    if state["status"] != "READY":
        return 1
    status, body, _ = api("GET", f"/api/v1/documents/{doc}/chunks", token=admin)
    check("MANAGER 能看到切片", status == 200 and body["data"]["total"] == state["chunkCount"] and "embedding" not in json.dumps(body))
    status, body, _ = api("GET", f"/api/v1/documents/{doc}/chunks", token=alice)
    check("VIEWER 看不到切片", status == 403)

    print("\n4. 流式问答（真实大模型接口）")
    status, body, _ = api("POST", "/api/v1/conversations", token=bob, body={"kbIds": [kb]})
    check("bob 不能在没有权限的库上建会话", status == 403 and code_of(body) == 40301)
    status, body, _ = api("POST", "/api/v1/conversations", token=alice, body={"kbIds": [kb]})
    check("alice 新建会话", status == 200)
    conversation = body["data"]["id"]

    out = ask(alice, conversation, "烟雾测试系统的默认服务端口是多少？", "问答")
    if out is None:
        return 1
    events, names, tokens_, headers_after = out
    check("事件顺序是 token… citations done", names[-2:] == ["citations", "done"] and names[0] == "token", " ".join(dict.fromkeys(names)))
    # 模型接口出 token 很快（十几个 token 只差几十毫秒），时间间隔不是判断流式的好依据；
    # 逐个到达的细节由真实 Tomcat 上的集成测试（ChatStreamingTest，用可控时序的桩）验证
    check("回答是逐个 token 事件发来的，不是整段一次性返回", len(tokens_) >= 3,
          f"{len(tokens_)} 个 token 事件，首尾相差 {round(tokens_[-1][2] - tokens_[0][2], 2)} 秒")
    check("响应头先于第一个 token 到达（等检索和模型的这段时间里，连接已经是活的）",
          headers_after < tokens_[0][2] - 0.3, f"响应头 {round(headers_after, 3)} 秒，第一个 token {round(tokens_[0][2], 2)} 秒")
    text = answer_text(events)
    print(f"      回答：{text[:120].replace(chr(10), ' ')}")
    check("回答包含正确的端口 18080", "18080" in text)
    citations = next(e[1]["items"] for e in events if e[0] == "citations")
    check("有引用，指向上传的文档", bool(citations) and citations[0]["docName"] == "烟雾测试手册.md" and "18080" in citations[0]["content"],
          f"{len(citations)} 条")
    done = events[-1][1]
    check("done 里有 messageId 和用量", bool(done["messageId"]) and done["usage"]["promptTokens"] is not None, str(done["usage"]))
    answer_id = done["messageId"]

    out = ask(alice, conversation, "那重启要执行什么命令？", "追问")
    if out:
        events2, names2, _, _ = out
        text2 = answer_text(events2)
        print(f"      回答：{text2[:120].replace(chr(10), ' ')}")
        check("追问也得到回答，包含重启命令", names2[-1] == "done" and "smokectl restart" in text2)

    out = ask(alice, conversation, "今天北京的天气怎么样？", "无关问题")
    if out:
        events3, names3, _, _ = out
        text3 = answer_text(events3)
        cits = next((e[1]["items"] for e in events3 if e[0] == "citations"), None)
        print(f"      回答：{text3[:80].replace(chr(10), ' ')}")
        check("无关问题：不编造，也不附带引用", names3[-1] == "done" and "没有找到" in text3 and cits == [])

    status, body, _ = api("GET", f"/api/v1/conversations/{conversation}/messages", token=alice)
    messages = body["data"]["items"]
    check("消息历史有 3 问 3 答，回答带引用", status == 200 and len(messages) == 6
          and [m["role"] for m in messages] == ["user", "assistant"] * 3
          and messages[1]["citations"] and messages[1]["status"] == "OK", f"{len(messages)} 条")
    status, body, _ = api("GET", "/api/v1/conversations", token=alice)
    check("会话标题取自第一个问题", body["data"]["items"][0]["title"].startswith("烟雾测试系统的默认服务端口"))
    status, body, _ = api("GET", f"/api/v1/conversations/{conversation}/messages", token=bob)
    check("bob 读不到 alice 的会话", status == 404 and code_of(body) == 40400)
    status, body, _ = api("GET", f"/api/v1/conversations/{conversation}/messages", token=admin)
    check("管理员也读不到别人的会话", status == 404)

    print("\n5. 反馈")
    status, body, _ = api("POST", f"/api/v1/messages/{answer_id}/feedback", token=alice, body={"rating": -1, "comment": "冒烟测试：点踩"})
    check("对回答点踩", status == 200 and body["data"]["rating"] == -1)
    status, body, _ = api("POST", f"/api/v1/messages/{answer_id}/feedback", token=alice, body={"rating": 1})
    check("再次提交是更新", status == 200 and body["data"]["rating"] == 1)
    status, body, _ = api("POST", f"/api/v1/messages/{answer_id}/feedback", token=bob, body={"rating": 1})
    check("别人不能评价", status == 404)

    print("\n6. 重新入库与删除")
    status, body, _ = api("POST", f"/api/v1/documents/{doc}/reindex", token=alice)
    check("VIEWER 不能重新入库", status == 403)
    status, body, _ = api("POST", f"/api/v1/documents/{doc}/reindex", token=admin)
    check("重新入库：响应是提交时的状态 PENDING，不受 Worker 抢先处理的影响",
          status == 200 and body["data"]["status"] == "PENDING", f"HTTP {status} {body and body.get('data') and body['data'].get('status')}")
    started = time.monotonic()
    while time.monotonic() - started < 180:
        state = api("GET", f"/api/v1/documents/{doc}", token=admin)[1]["data"]
        if state["status"] in ("READY", "FAILED"):
            break
        time.sleep(1)
    check("重新入库完成", state["status"] == "READY", f"{state['chunkCount']} 个切片")
    out = ask(alice, conversation, "日志文件保留多少天？", "重新入库后问答")
    if out:
        text4 = answer_text(out[0])
        print(f"      回答：{text4[:100].replace(chr(10), ' ')}")
        check("重新入库后仍能回答", out[1][-1] == "done" and "7" in text4)

    status, body, _ = api("DELETE", f"/api/v1/documents/{doc}", token=alice)
    check("VIEWER 不能删除文档", status == 403)
    status, body, _ = api("DELETE", f"/api/v1/documents/{doc}", token=admin)
    check("删除文档", status == 200)
    time.sleep(3)
    out = ask(alice, conversation, "烟雾测试系统的默认服务端口是多少？", "文档删除后问答")
    if out:
        text5 = answer_text(out[0])
        cits5 = next((e[1]["items"] for e in out[0] if e[0] == "citations"), None)
        check("文档删除后检索不到它", "没有找到" in text5 and cits5 == [], text5[:40])

    status, body, _ = api("DELETE", f"/api/v1/kbs/{kb}", token=admin)
    check("管理员删除知识库", status == 200)
    status, events6, _ = chat_stream(alice, conversation, "还能问吗？")
    check("知识库删除后，原会话不能再问", status == 403 and code_of(events6) == 40301, f"HTTP {status}")

    print("\n7. 接口文档")
    status, body, _ = request("GET", BASE, "/api/docs/openapi")
    paths = body["paths"] if body else {}
    check("接口文档不登录可读，包含全部接口", status == 200 and len(paths) >= 20, f"{len(paths)} 个路径")
    status, _, headers = request("GET", BASE, "/api/docs")
    check("文档界面入口重定向到界面", status == 302 and headers.get("Location", "").endswith("/api/swagger-ui/index.html"))

    failed = [r for r in results if not r[1]]
    print(f"\n共 {len(results)} 项，通过 {len(results) - len(failed)}，失败 {len(failed)}")
    for name, _, detail in failed:
        print(f"  失败：{name} {detail}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env bash
# 验证 instabox Secret 在宿主机和 Docker 容器内是否生效（结论记录在 docs/adr/0002）。
#
# 原理：Secret 只在环境变量里放"占位符"，出站代理在 HTTPS 请求头里把占位符换成真实值。
# 这里向一个会回显请求头的公共服务发请求，看服务端收到的是占位符还是被替换后的值。
#
# 准备（需要已登录 instabox 的终端；NAME 对应的 Secret 只用于本实验，值填一个无意义的假值）：
#   instabox secrets set IMPLMIND_PROBE --host httpbingo.org      # 隐藏输入，输入假值如 probe-12345
#   instabox secrets show <盒子名>                                  # 先看当前选择，选择时要保留已有的名称
#   instabox secrets select <盒子名> --secrets <已有名称>,IMPLMIND_PROBE
#   instabox secrets push <盒子名>                                  # 刷新运行中盒子的环境
#   然后新开一个 shell（让环境变量生效），再运行：
#   scripts/verify-instabox-secret.sh IMPLMIND_PROBE probe-12345
#
# 输出只有判断结果，不会打印任何请求头的内容。
set -uo pipefail

NAME="${1:-IMPLMIND_PROBE}"
EXPECTED="${2:-}"
CA_BUNDLE="${SSL_CERT_FILE:-/run/instabox/secrets/ca-bundle.pem}"
IMAGE="python:3.13-slim"

read -r -d '' PROBE <<'PY'
import json, os, ssl, sys, urllib.request

name = os.environ["PROBE_NAME"]
placeholder = os.environ.get(name, "")
expected = os.environ.get("PROBE_EXPECTED", "")

req = urllib.request.Request(
    "https://httpbingo.org/headers",
    headers={"Authorization": "Bearer " + placeholder},
)
try:
    with urllib.request.urlopen(req, timeout=15, context=ssl.create_default_context()) as resp:
        body = json.load(resp)
except Exception as exc:  # noqa: BLE001  证书校验失败、超时等都归为"请求没成功"
    reason = getattr(exc, "reason", exc)
    print(f"REQUEST_FAILED  {type(reason).__name__}: {str(reason)[:90]}")
    sys.exit(0)

headers = {k.lower(): v for k, v in body["headers"].items()}
value = headers.get("authorization", "")
if isinstance(value, list):
    value = value[0] if value else ""
got = value.removeprefix("Bearer ")

if not placeholder:
    print(f"NO_PLACEHOLDER  环境变量 {name} 不存在，盒子没有选中这个 Secret 或没刷新环境")
elif got == placeholder:
    print("NOT_SUBSTITUTED  服务端收到的仍是占位符")
elif expected and got == expected:
    print("SUBSTITUTED  服务端收到的是预期的真实值")
else:
    print(f"SUBSTITUTED  服务端收到的值与占位符不同（长度 {len(got)}），未提供预期值，无法进一步比对")
PY

run_host() {
  PROBE_NAME="$NAME" PROBE_EXPECTED="$EXPECTED" python3 -c "$PROBE"
}

run_container() {
  # $@ 追加到 docker run 的额外参数
  docker run --rm -e "$NAME" -e "PROBE_NAME=$NAME" -e "PROBE_EXPECTED=$EXPECTED" "$@" \
    "$IMAGE" python3 -c "$PROBE" 2>&1 | tail -1
}

echo "Secret 名称: $NAME"
echo "占位符是否存在于当前 shell: $([ -n "${!NAME:-}" ] && echo 是 || echo 否)"
echo
echo "[1] 宿主机（继承盒子的代理 CA 配置）"
echo "    $(run_host)"
echo
echo "[2] 容器，不做任何额外配置（只把占位符环境变量传进去）"
echo "    $(run_container)"
echo
echo "[3] 容器，额外挂载代理 CA 并设置 SSL_CERT_FILE"
if [ -r "$CA_BUNDLE" ]; then
  echo "    $(run_container -v "$CA_BUNDLE:/etc/instabox-ca.pem:ro" -e SSL_CERT_FILE=/etc/instabox-ca.pem)"
else
  echo "    跳过：读不到 CA 文件 $CA_BUNDLE"
fi

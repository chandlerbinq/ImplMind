# 0002 instabox Secret 在 Docker 容器内的生效条件

- 状态：已采纳
- 日期：2026-12-07（M0）

## 背景

`ARCHITECTURE.md` 第 8 节规定：在 instabox 上，模型 API key 使用组织 Secret，只向环境注入占位符，
真实密钥不落盘。`full` profile 下 Python 服务（`ai-api`、`ai-worker`）跑在 Docker 容器里，
M1 起它们要调用 LLM、Embedding、Rerank 的 HTTPS 接口。需要确认：**容器里发出的请求，占位符会不会被换成真实值。**

不确认的后果：容器带着占位符去调模型 API，得到 401，而且在 M3 部署时才暴露，排查成本很高。

## 机制

- Secret 只存在于 instabox 的加密存储中，盒子里的环境变量是**占位符**。
- 盒子的出站流量经过一个代理。请求发往 Secret 允许的主机、走 HTTPS 时，代理对 TLS 做拦截，
  把请求头里的占位符换成真实值。
- 为了让客户端信任这个代理，盒子在环境变量里配置了代理的 CA：`SSL_CERT_FILE`、`REQUESTS_CA_BUNDLE`、
  `CURL_CA_BUNDLE`（指向 `/run/instabox/secrets/ca-bundle.pem`），Node 用 `NODE_EXTRA_CA_CERTS`。
- 这些配置**只存在于盒子自己的环境里**。Docker 容器是独立的文件系统和环境，不会继承它们。

## 验证

用 `scripts/verify-instabox-secret.sh` 做实验：创建一个只用于实验的假值 Secret（允许主机 `httpbingo.org`），
向一个回显请求头的公共服务发请求，比较"本地发出的占位符"和"服务端收到的值"。结果：

| 场景 | 结果 |
|---|---|
| 宿主机（Python `urllib`） | 占位符被替换为真实值 |
| 容器，只传入占位符环境变量 | **失败**：`CERTIFICATE_VERIFY_FAILED`，请求发不出去 |
| 容器，挂载代理 CA 并设置 `SSL_CERT_FILE` | 占位符被替换为真实值 |
| 容器，同上，使用 `httpx` 0.29 | 占位符被替换为真实值 |
| 容器，同上，使用 `openai` SDK 3.65（`with_raw_response`） | 服务端收到的值等于预期真实值 |

最后两行是 M1 实际会用到的客户端，所以这个结论对本项目成立。

## 决策

**Secret 在容器内可用，但必须满足两个条件，缺一不可：**

1. **容器里要有代理 CA。** 把宿主机的 CA 文件只读挂载进容器，并设置 `SSL_CERT_FILE` 指向它。
   不做这一步，现象不是"占位符没被替换"，而是 TLS 握手直接失败。
2. **容器里要有占位符环境变量。** 占位符在盒子的环境里，容器不会自动继承，需要由 compose 显式传入。

`full` profile 在 M3 加入 Python 服务时按以下方式配置：

```yaml
# deploy/docker-compose.yml（M3）
x-ai-service: &ai-service
  environment:
    SSL_CERT_FILE: /etc/instabox-ca.pem
    LLM_API_KEY: ${LLM_API_KEY}            # 值是占位符，由宿主机环境提供
    EMBEDDING_API_KEY: ${EMBEDDING_API_KEY}
  volumes:
    - ${SSL_CERT_FILE}:/etc/instabox-ca.pem:ro
```

两点注意：

- `SSL_CERT_FILE` 在容器里会**替换**默认的系统 CA 集合，而不是追加。宿主机上的 `ca-bundle.pem`
  已包含公共根证书和代理 CA，所以访问其他 HTTPS 站点不受影响；如果以后换成只含代理 CA 的文件，会连不上其他站点。
- 非 instabox 环境（笔记本、其他云主机）没有这个 CA 文件，也没有占位符。该配置应当可选：
  CA 文件不存在时不挂载、不设置 `SSL_CERT_FILE`，`LLM_API_KEY` 等直接填真实密钥。

## 备选方案

| 方案 | 不采用的原因 |
|---|---|
| 把真实 API key 写进 `.env`，容器直接使用 | 真实密钥落盘，违背第 8 节；只作为非 instabox 环境的回退 |
| 容器使用 `network_mode: host` 并复用宿主机网络 | 不能解决 CA 信任问题，且破坏 compose 的网络隔离 |
| 在 Python 代码里关闭 TLS 校验 | 放弃传输层安全，不可接受 |

## 后果

- M3 编写 `full` profile 时按上面的方式传入 CA 和占位符；M3 部署验收增加一项：
  在 `ai-api` 容器内执行一次真实的 Embedding 调用。
- 不使用请求头传递凭证的 API（例如密钥放在 URL 查询参数里）无法被替换。当前三个模型接口
  （DeepSeek、SiliconFlow）都使用 `Authorization: Bearer`，不受影响；更换厂商时要先确认这一点。
- 数据库密码、Redis 密码、`JWT_SECRET`、`INTERNAL_TOKEN` 不是 HTTP 请求头凭证，**不能**走 Secret，
  继续放在 `.env`。
- `scripts/verify-instabox-secret.sh` 保留在仓库中，换盒子或升级 instabox 后可重新验证。
- 实验用的 `IMPLMIND_PROBE` 只含假值；验证完成后可以用 `instabox secrets rm IMPLMIND_PROBE` 删除。

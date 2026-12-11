# 0006 固定 pgvector 镜像版本

- 状态：已采纳
- 日期：M1 第 6 步之后

## 背景

compose、Python 测试、Java 测试都使用浮动标签 `pgvector/pgvector:pg18`。2026-12 该标签更新到
pgvector 1.0.0，其中 `hnsw.iterative_scan` 的默认值从 `off` 变为 `strict_order`。结果：

- CI 拉到新镜像，两个依赖旧默认值的测试失败；开发库是用旧镜像创建的（0.8.7），本机测试看不出问题。
- 开发、测试、将来的演示环境可能各自运行不同版本的 pgvector，同一个查询的行为不一致。

## 决定

三处统一固定为 `pgvector/pgvector:0.8.7-pg18`：

| 位置 | 说明 |
|---|---|
| `deploy/docker-compose.yml` | 运行环境 |
| `ai/tests/conftest.py`（`PG_IMAGE`） | Python 测试 |
| `server/src/test/.../TestcontainersConfiguration.java` | Java 测试 |

`ai/tests/test_image_pins.py` 校验三处一致，且标签带明确的版本号；`ARCHITECTURE.md` 第 3 节同步写明。

选 0.8.7 而不是 1.0.0 的原因：它就是开发库正在运行的版本（镜像摘要与本机已有镜像相同），
不需要对已有数据执行扩展升级；代码要求的下限是 0.8.0，两个版本都通过了全部测试。

## 升级 pgvector 的步骤

升级是一次有意的操作，不会因为镜像更新而发生：

1. 同时修改上面三处和 `ARCHITECTURE.md`，`test_image_pins.py` 会提示遗漏。
2. 对已有的库执行 `ALTER EXTENSION vector UPDATE;`（扩展的 SQL 部分不会随镜像自动升级）。
3. 重新运行全部测试，并关注 `hnsw.*` 默认值是否变化。检索代码总是显式设置
   `hnsw.iterative_scan` 和 `hnsw.ef_search`，不依赖默认值。

## 未处理

`redis:7-alpine` 同样是浮动标签，但只固定了主版本，目前没有因此出过问题，暂不处理。

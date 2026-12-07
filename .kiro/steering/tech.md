# 技术约束

## 技术栈（不得擅自更换）
- 前端：Vue 3 + TypeScript + Vite + Element Plus + Pinia；SSE 用 fetch + ReadableStream。
- 后端：Java 25、Spring Boot 4.1.x、Maven、Spring Security + JWT、MyBatis-Plus、Flyway、springdoc-openapi；开启虚拟线程。
- AI 服务：Python 3.13、FastAPI、Pydantic v2、uv、psycopg 3、openai SDK（OpenAI 兼容接口）、jieba。
- 存储：PostgreSQL 18 + pgvector（HNSW），Redis（缓存、限流、Stream 队列），本地卷存文件。
- Embedding 维度固定 1024（bge-m3）。
- 部署：Docker Compose，GitHub Actions。

## 边界规则
- Java 负责认证、权限、业务和 SSE 转发；Python 负责解析、切分、检索、生成。
- Python 服务不对外暴露，只接受带 `X-Internal-Token` 的请求；检索必须按 Java 传入的 `kbIds` 过滤。
- 表结构只由 Java 侧 Flyway 管理，Python 不建表、不改表。Python 只写 `chunk`、`ingest_task` 状态和 `document` 的状态字段。
- 接口、错误码、SSE 事件格式以 `docs/ARCHITECTURE.md` 第 5 节为准。

## 编码规范
- 统一响应 `{code, message, data, traceId}`；ID 在 JSON 中以字符串返回。
- SQL 全部参数化，MyBatis 不用 `${}` 拼接用户输入。
- 密钥只从环境变量读取，不写进代码、配置文件或日志；只提交 `.env.example`。
- 格式化：Java 用 Spotless（google-java-format），Python 用 ruff，前端用 ESLint + Prettier。
- 提交信息用 Conventional Commits；功能分支 `feat/xxx`、`fix/xxx`。

## Git 提交规则
- 仓库：https://github.com/chandlerbinq/ImplMind，默认分支 `main`。
- 每完成一个功能且测试通过，立即提交，一个提交只做一件事；提交后推送当前功能分支。
- 提交前确认 `git status` 中没有 `.env`、密钥和数据文件。
- 合并到 `main`、打阶段标签（`m0`、`m1` …）前，先向开发者说明改动并得到确认。
- 不使用 `git push --force`、`git reset --hard` 等改写历史的命令，除非开发者明确要求。
- 权限过滤、上传校验、入库幂等必须有测试。

## 运行环境（instabox 云服务器）
- 4 vCPU / 8GB 内存，系统盘 `/` 16GB，数据盘 `/data` 20GB，均为持久盘；`/tmp` 是 tmpfs，重启清空。
- 免费版：空闲 30 分钟暂停（保留进程）；单次运行有时长上限，到时暂停并有冷却期。
- 不在服务器上运行本地模型；Embedding、Rerank、大模型都调用外部 API。
- 全量运行内存控制在 5GB 以内，各容器设置内存限制。
- 工具链（JDK 等）安装在 `/data/home` 下（如 SDKMAN），避免占用系统盘。

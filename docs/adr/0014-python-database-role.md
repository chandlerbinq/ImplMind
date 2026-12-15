# 0014 Python 专用的数据库角色（M2）

- 状态：已采纳
- 日期：M2 第 6 步

## 背景

`ARCHITECTURE.md` 第 4 节规定"表结构只由 Java 侧 Flyway 管理，Python 只写 `chunk`、`ingest_task` 状态和 `document` 的状态字段"。
到目前为止这条边界只靠代码自觉：Python 用和 Java 同一个账号（`POSTGRES_USER`，官方镜像里它是超级用户）连接，一个 bug 或一次提示词注入之后的越权就能读 `sys_user` 的密码哈希、改任何表。
ADR 0003 把"Python 专用的受限角色"记为遗留项，M1 合并前的审查把它改到 M2，因为角色要由 Java 侧的 Flyway 脚本创建。

我读了 Python 实际执行的全部 SQL（`app/ingest/repository.py`、`app/retrieval/search.py`），授权以它为准。

## 决定

### 角色与授权

`V2__ai_role.sql` 创建角色 `implmind_ai`，只授予 Python 用得到的权限，其余一律不给：

| 表 | 授予 | Python 的用途 |
|---|---|---|
| `chunk` | `SELECT`、`INSERT`、`DELETE` | 入库写入、重新入库和删除时清理、检索。**没有 `UPDATE`**：重新入库是"先删后插"，从不改行 |
| `document` | `SELECT`；`UPDATE (status, chunk_count, error_msg)` | 读文件信息；写处理状态、切片数、失败原因 |
| `ingest_task` | `SELECT`；`UPDATE (status, attempts, started_at, finished_at, error_msg)` | 认领任务、记录结果。**没有 `published_at`**：那是 Java 的补偿投递用的 |
| `knowledge_base` | `SELECT` | 检索时过滤已删除的知识库 |
| 其余所有表 | 无 | `sys_user`、`kb_member`、`conversation`、`message`、`feedback`、`eval_*`、`flyway_schema_history` 都读不到 |

- 比 ARCHITECTURE 14 节原先写的"其余表只读"更严：Python 不需要读用户表（密码哈希）和会话消息（客户现场的提问和回答），不给就不会泄露。
- 不使用 `ALTER DEFAULT PRIVILEGES`：以后新增的表，角色默认什么都访问不到，必须由新的 Flyway 脚本显式授权。
- 角色属性：`NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT`，不是任何角色的成员；没有 schema 的 `CREATE` 权限（PostgreSQL 15 起 `public` 默认如此，测试里验证）。
- `updated_at` 由触发器设置，触发器改的是 `NEW` 而不是用户的 `SET` 列表，所以不需要给 `updated_at` 的 `UPDATE` 权限。`chunk` 的主键是 identity 列，插入不需要序列的权限（测试里验证）。

### 创建与口令

| 决定 | 原因 | 放弃的做法 |
|---|---|---|
| V2 里创建角色时是 `NOLOGIN`、没有口令；`IF NOT EXISTS` | 角色是**集群级**的，同一个集群里的另一个库（如 devtools 建的评测库）再执行 V2 时角色已存在，只需要重新授权。没有口令之前谁也登不上来，不存在"带着空口令或默认口令的账号" | 在脚本里写默认口令 |
| 口令不进 Flyway：Java 每次启动时用 `AI_DB_PASSWORD` 同步（`ALTER ROLE implmind_ai LOGIN PASSWORD …`） | 口令不写进迁移脚本、不经过 Flyway 的占位符（占位符值可能出现在日志里），也不会因为"V2 只执行一次"而无法更换口令：改环境变量、重启 Java 即可轮换 | Flyway 占位符 `${ai_db_password}`；单独的轮换脚本 |
| 同步用 `set_config(…, true)` 绑定参数传口令，再在 `DO` 块里用 `format('%L')` 拼出 `ALTER ROLE` | `ALTER ROLE` 不能带参数；`%L` 做正确的转义，口令里有引号也不会破坏语句；语句文本里不含口令，开 `log_statement = ddl` 也不会把口令记进日志。**失败路径（ADR 0016 I1）**：动态语句一旦报错，PostgreSQL 在 `CONTEXT` 里会原样打印整条语句，口令就在里面；所以 `DO` 块里捕获异常，用只含 `SQLSTATE` 的信息重新抛出 | 在 Java 里拼接字符串；在客户端预先算出 SCRAM 校验值（口令连明文都不到服务器，但要自己实现 SCRAM，对这个项目不值得） |
| `AI_DB_PASSWORD` 缺失、少于 16 个字符或含 NUL 时 Java 启动失败 | 与 `INTERNAL_TOKEN`、`JWT_SECRET` 一致：宁可启动失败，也不带着没有口令的角色运行（那样 Python 连不上，错误出现在别的地方） | 缺失时跳过同步 |
| 执行迁移的账号需要 `CREATEROLE`（官方镜像里 `POSTGRES_USER` 是超级用户，满足） | `CREATE ROLE` 和 `ALTER ROLE` 的前提。如果以后迁移账号降权，要么给它 `CREATEROLE`，要么由运维预先创建角色（`IF NOT EXISTS` 会跳过创建，授权仍会执行） | |

**前置条件（ADR 0016 S8）**：角色创建时是 `NOLOGIN`，口令只由 Java 启动时同步，`devtools/ingest_docs.py` 不同步。所以在一个全新的集群上，必须先启动过一次 Java，Python 的服务和评测才连得上。**已存在的角色（ADR 0016 S7）**：V3 无论角色是谁建的，都重设 `NOSUPERUSER NOCREATEDB …`，运维预先建成宽权限的角色不会让"受限角色"名不副实。

### Python 一侧

- 新增配置 `AI_DB_PASSWORD`（必填，没有默认值）；用户名固定为 `implmind_ai`（`Settings.ai_db_user`，默认值，不在 `.env.example` 里）。
- API 进程和入库 Worker 的连接池用这个账号；启动自检的"缺少必填配置"清单里，`POSTGRES_PASSWORD` 换成 `AI_DB_PASSWORD`。
- `POSTGRES_USER`、`POSTGRES_PASSWORD`（属主账号）**不再被服务进程使用**，生产容器里不应该给 `ai` 的容器这两个变量；只有 `devtools/ingest_docs.py` 还用它们：它要建库、执行迁移、登记用户和知识库，是只在开发机上运行的工具，用属主账号。`eval/run_eval.py` 只读，用服务账号。
- 连接函数 `build_conninfo`、`create_pool` 新增参数 `owner`，默认是服务账号；要用属主账号必须显式写 `owner=True`，调用点一眼能看出来。

### 测试

- Java：用真实的 PostgreSQL，以 `implmind_ai` 登录，逐项验证"允许的都成功、不该有的权限都被拒绝（SQLSTATE 42501）"：每张表的读、写、删，列级更新（允许的列成功，`file_hash`、`deleted`、`published_at` 等被拒绝），建表、删表、改表、`TRUNCATE`、创建角色，切换到属主角色；角色属性；错误口令登不上。口令轮换和含引号的口令。另起一个空的 PostgreSQL，跑 Flyway，验证 V2 创建出 `NOLOGIN` 的无口令角色，并且在同一集群的第二个库里再执行也成功。
- Python：Python 的测试夹具本来就直接执行 Java 的迁移脚本，所以 V2 自动生效；新增测试用 `implmind_ai` 账号跑一遍仓储层和检索的全部操作，证明收紧之后 Python 自己的 SQL 都还能执行。其余需要数据库的测试仍用测试容器的账号连接。

## 影响

- `ARCHITECTURE.md` v1.4：第 8 节补数据库角色，第 14 节 M2 条目改为实际方案，变更记录。
- `.env.example`：新增必填项 `AI_DB_PASSWORD`；说明 `POSTGRES_PASSWORD` 只给 Java 和开发工具。
- 新增 `V2__ai_role.sql`、`common/db/` 下的口令同步组件；`ai/app/core/{config,db,resources}.py`、`ai/app/ingest/run.py`、`ai/devtools/ingest_docs.py` 改用新账号。
- 以后新增 Python 要访问的表或列，必须有新的 Flyway 脚本显式授权；Java 的权限矩阵测试会在漏授权或多授权时失败。

## 已知局限

- 角色仍然能读 `document` 的全部列（含 `storage_path`、`file_hash`）和 `chunk` 的全部内容：检索和入库本来就需要它们。
- 角色和口令是集群级的：同一个 PostgreSQL 集群里的所有库共用一个 `implmind_ai` 口令。单集群单项目的部署下不是问题。
- 只限制了"能做什么"，没有限制"能连谁的数据"：Python 仍然可以读所有知识库的 `chunk`，按 `kbIds` 过滤是代码层面的约束（ARCHITECTURE 第 4 节）。行级安全（RLS）可以做到，但要在每个连接上设置会话变量，对这个阶段过重。

# 目录规范

```
ImplMind/
├── .kiro/steering/          # Kiro 项目上下文
├── .github/workflows/       # CI
├── docs/
│   ├── ARCHITECTURE.md      # 唯一设计依据
│   ├── adr/                 # 架构决策记录 NNNN-标题.md
│   └── eval/                # 评测报告
├── server/                  # Java，Spring Boot（Maven）
│   └── src/main/java/com/implmind/server/
│       ├── common/          # 统一响应、异常、traceId、配置
│       ├── security/        # JWT、过滤器、权限
│       ├── user/
│       ├── kb/              # 知识库与成员
│       ├── document/        # 上传、存储、入库任务
│       ├── chat/            # 会话、消息、SSE 转发、AI 客户端
│       ├── feedback/
│       └── eval/            # 评测用例、统计
│   └── src/main/resources/db/migration/   # Flyway 脚本 V1__init.sql ...
├── ai/                      # Python，FastAPI（uv）
│   ├── app/
│   │   ├── api/             # 内部接口路由
│   │   ├── chat/            # 问答编排、引用、SSE 事件
│   │   ├── core/            # 配置、日志、鉴权、数据库连接
│   │   ├── ingest/          # 解析器、切分、Worker
│   │   ├── retrieval/       # 向量/关键词检索、RRF、Rerank
│   │   ├── llm/             # 模型与 Embedding 客户端
│   │   └── prompts/         # 提示词模板
│   ├── devtools/            # 开发工具：把本机文件入库（ingest_docs.py）
│   ├── eval/                # run_eval.py、指标、裁判、报告渲染（评测集和文档在仓库外）
│   └── tests/
├── web/                     # Vue 3 前端
│   └── src/{api,views,components,stores,router,utils}/
├── mcp/                     # MCP Server（M5）
├── deploy/
│   ├── docker-compose.yml   # profile：infra / full
│   ├── nginx/
│   ├── prometheus/
│   └── grafana/
└── scripts/                 # 备份、初始化等脚本
```

## 文件与数据存放
- 代码和文档：`/data/projects/ImplMind`，Git 管理，每天推送 GitHub。
- 运行数据（不入 Git）：`/data/appdata/implmind/{postgres,redis,uploads,backup}`，Compose 用 bind mount 挂载。
- 评测数据（不入 Git）：`/data/appdata/implmind/eval/`，含脱敏后的真实项目文档、评测集和评测结果。仓库是公开的，评测集、文档、逐题的问题与回答都不进仓库，`docs/eval/` 的报告只含汇总。
- 不在 `/tmp` 存放需要保留的数据。

## 命名
- Java 包按业务划分，每个包内 `controller / service / mapper / entity / dto`。
- 数据库表、字段用 snake_case；Java 用 camelCase；JSON 字段用 camelCase。
- Flyway 脚本只新增，不修改已执行的脚本。

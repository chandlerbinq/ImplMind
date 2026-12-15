# 0012 文档上传、入库任务的投递与补偿（M2）

- 状态：已采纳
- 日期：M2 第 4 步

## 背景

`ARCHITECTURE.md` 7.1 给了上传流程，5.6、5.7 给了任务消息和文档状态机。落地时要决定：文件类型怎样校验、文件怎样落盘才不会留下垃圾、
消息怎样投递并保证"数据库里有任务就最终一定会被投递"、删除和重新入库的细节，以及 Java 与 Python 对这些约定的衔接。

## 决定

### 上传校验

扩展名和文件头**都**要符合，任何一个不符返回 41500。

| 类型 | 文件头检查 | 原因 |
|---|---|---|
| `pdf` | 以 `%PDF-` 开头 | |
| `docx` | 以 ZIP 的 `PK\x03\x04` 开头，且 ZIP 的目录里有 `[Content_Types].xml` 和 `word/document.xml`；只读目录里的条目名，不解压，条目数最多 10000 | 任何 ZIP 都以 `PK` 开头，只看前 4 字节会把 `.zip`、`.xlsx` 改个扩展名就放进来。不解压是为了不被压缩炸弹拖垮 |
| `md` | 没有魔数。要求是合法的 UTF-8（允许 BOM），且不含 `NUL` 字节 | 纯文本没有文件头；二进制文件改成 `.md` 会在 Python 里解析出乱码，在入口拒绝比让 Worker 失败好 |

- 大小：1 字节到 `UPLOAD_MAX_SIZE_MB`（默认 50）。空文件返回 40001；超过返回 41300。边写边数字节，超过上限就中止，不依赖请求头里的长度。`UPLOAD_MAX_SIZE_MB` 不能超过 50：Spring 的 `max-file-size` 是 50MB、`max-request-size` 是 51MB（7.1 要求三处一致），启动时检查。
- 文件名：只保留最后一个 `/` 或 `\` 之后的部分，去掉控制字符和首尾空白，1–255 个字符，只写数据库。浏览器传来的 `Content-Type` 不可信，忽略。
- 哈希：SHA-256，小写十六进制，对实际存下来的字节计算。Python 读文件时用同一个值核对。

### 落盘顺序

1. 流式写入同一知识库目录下的临时文件（`{kbId}/.upload-{uuid}.tmp`），边写边算哈希、数字节。
2. 校验文件头；同库同哈希的未删除文档存在 → 40901（此时临时文件已删除）。
3. 临时文件原子地改名为 `{kbId}/{uuid}.{ext}`（扩展名来自白名单，不用用户提供的任何字符）。
4. 一个事务里写 `document`（`PENDING`）和 `ingest_task`（`index`）。事务失败（包括并发上传同一文件时唯一索引报错，那也是 40901）就删除已落盘的文件。
5. 事务提交之后投递（见下）。

任何一步失败都不会留下文件：临时文件在 `finally` 里删除，正式文件在事务失败时删除。

### 投递与补偿

数据库里有任务，最终就一定会被投递；投递只是"尽快"，补偿保证"最终"。

- **投递**：事务提交之后立刻 `XADD`，成功后写 `published_at`（条件是 `published_at IS NULL`）。`XADD` 失败只记日志，不影响接口返回。
- **消息字段**：
  - `index`、`reindex`：`taskId, action, docId, kbId, filePath, fileHash`；
  - `delete_doc`：`taskId, action, docId, kbId`（5.6 写的是 `kbId`、`filePath`、`fileHash` 为空，但 Python 的核对对"有值"才比较，带上 `kbId` 让它多核对一项）；
  - `delete_kb`：`taskId, action, kbId`。
- **补偿**：定时任务，每 5 分钟扫描两类任务，每次最多 100 条，按 id 顺序重新投递：①`status = PENDING AND published_at IS NULL AND created_at < now() - 1 分钟`（`XADD` 没成功或没来得及）；②**ADR 0016 I5 新增**：`status = PENDING AND published_at < now() - 30 分钟`（`XADD` 成功之后消息丢了：Redis 崩溃时 AOF 最多丢 1 秒，或被 `MAXLEN` 裁剪；否则文档永远停在 `PENDING`，重新入库和删除都返回 40902）。重投之后把 `published_at` 刷新为现在，否则每 5 分钟重投一次。阈值 `implmind.ingest.republish-after`（默认 30 分钟）。1 分钟的余量是为了不和刚提交、正在做第一次投递的请求抢。
- **重复投递无害**：`XADD` 成功但写 `published_at` 失败，补偿会再投一次。Python 的 Worker 靠条件更新认领任务（5.6 防重复消费），第二条消息会被识别为"已完成或次数用尽"直接确认。
- **单实例**：补偿任务没有分布式锁，只部署一个 Java 实例（10.2）。多实例时重复投递仍然无害，只是白做。
- **文件权限（ADR 0016 I4）**：上传目录 `rwxr-x---`，文件 `rw-r-----`（显式设置：`Files.createTempFile` 默认是 `rw-------`，改名后保留，另一个用户或容器里的 Python 会读不了，错误现象是"重试 3 次后失败"，看上去像共享卷故障）。共享卷的约定：Java 和 `ai` 容器以同一个组运行（M3 的 compose 里指定）。
- **已接受的风险（ADR 0016 S10）**：Spring 在进控制器之前就解析 multipart、把文件写到临时目录，权限检查在服务里，所以没有权限的已登录用户也能让服务器收完 50MB 才得到 403（`/tmp` 在 instabox 上是内存）。需要登录，单次不超过 51MB；M3 部署时在 nginx 层限流。
- Stream 用 `MAXLEN ~ 10000` 近似裁剪：已确认的消息留在 Stream 里，不裁剪会一直占用 Redis 的内存（上限 200MB）。裁剪只会丢掉最老的消息；在正常速率下它们早已处理完，万一丢掉了未处理的，补偿任务也不会重投它们（`published_at` 已写），所以裁剪长度要远大于可能的积压量。

### 文档操作

| 操作 | 规则 |
|---|---|
| 重新入库 | 只允许 `READY`、`FAILED`。条件更新 `status = 'PENDING'`（`WHERE status IN ('READY','FAILED')`，同时清掉 `error_msg`），影响行数为 0 就是 40902。同一事务写 `reindex` 任务。重新入库期间文档不是 `READY`，检索看不到它（6 节的 SQL） |
| 删除 | 只允许 `READY`、`FAILED`，条件更新 `deleted = true`，同一事务写 `delete_doc` 任务。提交之后：投递，并删除磁盘上的文件（尽力而为，失败只记日志）。文档行保留（软删除），同库同哈希可以重新上传 |
| 切片列表 | 只有 MANAGER，分页，按 `chunk_index` 排序；不返回向量和分词。调试用 |
| 删除知识库 | 第 3 步写的 `delete_kb` 任务，现在提交之后也会立刻投递。文件**不**删除：知识库是软删除，保留文件才有可能恢复。文档删除则是用户明确要删这份资料，所以删文件 |

### 访问判断

- 列表和详情：该库的成员（VIEWER 也行）；上传、切片、重新入库、删除：该库的 MANAGER。
- 按文档 id 访问时，MEMBER 对"不存在的文档"和"存在但所在库无权访问"得到同样的 40301，不暴露 id；ADMIN 对不存在的得到 40401。
- 响应里没有 `storage_path` 和 `file_hash`：它们是内部信息。

### 响应

- 文档视图：`id, kbId, fileName, fileType, fileSize, status, chunkCount, errorMsg, uploadedBy, createdAt, updatedAt`。
- 上传返回 `{document, task: {id, action, status}}`（5.3"返回文档及任务"）。
- 列表按 id 倒序（新上传的在前），前端轮询用。

## 影响

- `ARCHITECTURE.md` v1.4：5.3 补文档接口，5.6 补消息字段和补偿细节，7.1 补校验和落盘顺序，变更记录。
- `.env.example`：`UPLOAD_MAX_SIZE_MB` 注明不超过 50；`INGEST_STREAM` 注明 Java 和 Python 共用。
- 新增 `document` 包的实体、映射器、服务和控制器，以及 `ingest` 的投递和补偿组件。
- `KbService.delete` 提交之后投递 `delete_kb` 任务。

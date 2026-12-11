# 0009 认证与权限的实现约定（M2）

- 状态：已采纳
- 日期：M2 第 1 步

## 背景

`ARCHITECTURE.md` 对认证只定了结果：BCrypt 密码、access token 30 分钟、refresh token 7 天存 Redis、
登录失败 5 次锁定 15 分钟、启动时用环境变量创建初始管理员。落地时还有几处要决定：token 里放什么、
禁用账号怎样立即生效、锁定对什么计数、锁定时返回什么错误码、`AccessDeniedException` 怎样映射
（ADR 0003 留给 M2 的遗留项）。

## 决定

### Token

| 决定 | 原因 | 放弃的做法 |
|---|---|---|
| access token 是 JWT（HS256），密钥来自 `JWT_SECRET`，至少 32 字节，启动时自检，缺失、过短或还是示例值就拒绝启动 | 只有一个签发方和一个验证方，不需要公私钥；与"密钥缺失就不启动"的其它配置一致 | RS256 |
| 声明只有 `sub`（用户 id）、`jti`、`iat`、`exp`，**不放角色** | 角色和启用状态会变，放进 token 的值在过期前一直是旧的 | 在 token 里放 `role` |
| 每个请求按 `sub` 查一次 `sys_user`（主键查询），确认 `enabled` 并取当前的 `system_role` | 禁用账号、改角色立即生效；一次主键查询的开销可以忽略 | 用 Redis 缓存用户状态（多一处要失效的缓存，改了角色忘记失效就是越权） |
| refresh token 是不透明的随机串（32 字节，Base64URL），Redis 只存它的 SHA-256 摘要，值为用户 id，有效期 7 天 | Redis 内容泄露时拿不到可用的 token；不透明串可以直接作废 | 把 refresh token 也做成 JWT（无法作废） |
| `/auth/refresh` 每次轮换：旧 refresh token 立即作废，返回新的一对 | 缩短 refresh token 被盗后的可用窗口 | 不轮换 |
| 每个用户的全部 refresh token 摘要记在一个 Redis 集合里，禁用账号、重置密码时一次作废 | 否则被禁用的账号还能刷新出新的 access token（虽然会被"每请求查用户"挡住，但不应该留着） | 只能逐个作废 |
| 登出只作废这一个 refresh token，已经签发的 access token 在到期前仍然有效（最长 30 分钟） | 设计文档已约定。立即失效需要 access token 黑名单，代价大于收益。禁用账号不受此影响（每请求检查）；重置密码后旧 access token 最长还能用 30 分钟，这是已知的边界 | access token 黑名单 |

### 登录与锁定

| 决定 | 原因 |
|---|---|
| 失败计数的键是用户名的 SHA-256（`login:fail:{摘要}`），**不存在的用户名同样计数** | 否则"锁定"与否会暴露账号是否存在；摘要避免把不可信的输入直接拼进键 |
| 5 次失败后写入锁定键（`login:lock:{摘要}`，15 分钟），计数清零。锁定期间不检查密码，即使密码正确 | 设计文档 8 节；锁定期间继续检查密码，攻击者仍能无限次试 |
| 锁定时返回 **42900**（HTTP 429），文案"登录失败次数过多，请 15 分钟后再试" | 5.2 已有该错误码，不新增；对不存在的用户名也一样 |
| 账号不存在、密码错误、账号被禁用，统一返回 40103 | 不暴露账号状态 |
| 账号不存在时仍做一次 BCrypt 比较（对固定的假哈希） | 抹平响应时间，防止通过快慢区分账号是否存在 |
| 密码超过 72 字节直接按 40103 处理 | BCrypt 只取前 72 字节，超出的部分被忽略：`A`×72 加任意后缀都会"匹配" |
| 成功登录清除计数；更新 `last_login_at` | |

已知的代价：锁定按用户名而不是按来源 IP，任何人都可以通过反复输错来锁住 `admin` 15 分钟。单用户部署下可以接受；要防的话需要按 IP 限流，放在 M4 评估。

### 密码规则与初始管理员

- 密码长度 8–72 字节（BCrypt 的上限）；BCrypt 强度用默认值（10）。创建用户、重置密码、初始管理员都用同一条规则。
- 初始管理员：启动时 `sys_user` 为空，才用 `ADMIN_USERNAME`、`ADMIN_PASSWORD` 创建 ADMIN；写入用 `ON CONFLICT DO NOTHING`，两个实例同时启动也不会重复。表为空而变量缺失或不符合密码规则，**启动失败**并说明原因，不使用任何默认密码。表不为空则整个跳过，不会改已有账号的密码。日志只记录用户名，不记录密码。

### 过滤器链与错误映射

- 无状态；关闭 CSRF（只用 `Authorization` 头，不用 Cookie）。公开的只有 `POST /api/v1/auth/login`、`POST /api/v1/auth/refresh` 和 `/actuator/health`；其余请求（包括不存在的路径）都要认证，所以未登录访问不存在的路径得到的是 401，不泄露路径是否存在。
- 401 在过滤器链里写出（`AuthenticationEntryPoint`），格式和其它错误一样是 `{code, message, data, traceId}`。`TraceIdFilter` 在最前面，所以 401、403 也带 traceId。
- token 过期 → 40102；缺失、格式错误、签名不对、已被禁用的用户 → 40101。
- 已登录但角色不够（如 MEMBER 访问 ADMIN 接口）→ HTTP 403，错误码 **40300**。这是 5.2 里"未列出的框架层错误取 HTTP 状态码 × 100"那条规则的结果，新增枚举 `FORBIDDEN`。无权访问某个知识库仍是 40301。
- `GlobalExceptionHandler` 显式处理 `AccessDeniedException` 和 `AuthenticationException`，不让它们落进"未预期异常"变成 500（ADR 0003 的遗留项）。
- 方法级的 `@PreAuthorize("hasRole('ADMIN')")` 用于 ADMIN 接口；知识库级的权限（MANAGER、VIEWER）由服务层的权限判断完成，见 7.4，不放在注解里。

## 影响

- `ARCHITECTURE.md` v1.4：5.2 补 40300 和 42900 的含义，5.3 补认证接口的约定，第 8 节补充，变更记录新增。
- 新增依赖：`spring-boot-starter-security`、`spring-boot-starter-oauth2-resource-server`（用其中的 Nimbus 签发和验证 JWT），测试用 `spring-security-test`。
- 新增配置：`JWT_SECRET` 已在 `.env.example`，启动自检；`ADMIN_PASSWORD` 的规则写进 `.env.example` 的注释。
- 每个受保护的请求多一次主键查询。
- 演示地址发布前必须替换管理员口令：它是公开可达的、能访问所有知识库的账号，8 位的口令经不起暴力猜测（锁定按用户名，挡不住分布式的试探）。

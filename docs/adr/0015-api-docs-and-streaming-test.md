# 0015 接口文档（springdoc）与真实服务器上的 SSE 测试（M2）

- 状态：已采纳
- 日期：M2 第 7 步

## 背景

M2 的验收是"通过接口文档走通全部流程"（ARCHITECTURE 第 14 节）。第 3 节写了接口文档用 springdoc-openapi、路径 `/api/docs`，但没有回答：用哪个版本、文档本身要不要登录、怎么保证新增接口不会漏掉文档、SSE 接口怎么描述。
另外，前 5 步所有 SSE 测试都跑在 MockMvc 上，MockMvc 把响应攒在内存里，**看不出事件是不是逐个到达**，也模拟不了真正的客户端断开；这是流式输出的核心，需要在真实的 Tomcat 上测一次。

## 决定

### 接口文档

| 决定 | 原因 | 放弃的做法 |
|---|---|---|
| `springdoc-openapi-starter-webmvc-ui` **3.2.0** | 技术栈固定为 Spring Boot 4.1.x（`tech.md`）。springdoc 3.2.0 基于 Boot 4.1.2；最新的 3.3.0 基于 Boot 4.2.0，会把我们不打算跟的版本线拉进来 | 3.3.0；2.x（对应 Boot 3） |
| 界面入口 `/api/docs`（重定向到 `/api/swagger-ui/index.html`），OpenAPI JSON `/api/docs/openapi`，都在 `/api/` 前缀下 | 与 ARCHITECTURE 第 3 节一致；M3 的 nginx 只需要一条 `location /api/` | springdoc 默认的 `/swagger-ui.html`、`/v3/api-docs`（要另配 nginx 路由） |
| 开关 `API_DOCS_ENABLED`，默认开启；关闭时文档和界面都不注册，访问得到和任何未知路径一样的 401 | 开发和演示需要它；对公网发布时可以一键关掉，不泄露接口清单 | 只在某个 profile 下启用（要再引入 profile 管理） |
| 开启时，文档和界面**不需要登录**；接口本身照常要求 Bearer token | 文档只描述接口，不含数据；评审者和前端开发者不登录也能看。界面右上角的 Authorize 按钮填入 `/auth/login` 返回的 `accessToken` 就可以试调所有接口 | 文档也要登录（界面无法带着 token 取 JSON，要额外配置） |
| 每个控制器有 `@Tag`，每个接口有 `@Operation(summary)`；登录和刷新标明不需要认证；SSE 接口的 `description` 写出事件格式 | 默认生成的文档只有方法名，走不通流程；SSE 接口返回 `void`，不写就什么都看不出 | 只依赖自动生成 |
| 一个测试读取 Spring 的全部接口映射，逐个核对它们都出现在文档里、有标签和摘要、认证要求正确 | 以后新增接口漏了文档，测试就会失败，而不是靠评审发现 | 手工维护一份"应有接口"的清单（清单本身会过期） |

响应外壳 `{code, message, data, traceId}` 由 `ApiResponse<T>` 泛型自动生成；错误码表在 ARCHITECTURE 5.2，文档首页的说明里指向它，不在每个接口上重复。

### 真实服务器上的 SSE 测试

用 `@SpringBootTest(webEnvironment = RANDOM_PORT)` 启动真实的 Tomcat，用 JDK 的 `HttpClient` 做客户端，Python 仍由测试内的桩服务充当（可以控制每个事件的发送时间）。验证三件 MockMvc 验证不了的事：

1. **响应头在第一个 token 之前就到达了**：桩服务先停 1 秒再发第一个事件，客户端应当在 1 秒之内拿到响应头。
2. **事件逐个到达**：桩服务每隔 300 毫秒发一个 token，客户端读到每个 token 的时间应当也拉开了间隔，而不是最后一起到。
3. **客户端真的断开**：客户端读到第一个 token 后关闭连接，桩服务应当发现到 Python 的连接被关闭了，数据库里保存一条 `ERROR` 的回答，内容是已经送达的部分文本，会话锁已释放。

这个测试会多启动一套应用上下文和容器（约 10 秒）。

## 影响

- `ARCHITECTURE.md` v1.4：第 3 节接口文档一行补路径和开关，第 8 节补文档是否公开，12.1 补流式测试，变更记录。
- `.env.example`：新增 `API_DOCS_ENABLED`。
- 新增依赖 `springdoc-openapi-starter-webmvc-ui:3.2.0`；`SecurityConfig` 在开启时放行 `/api/docs/**` 和界面的静态资源 `/api/swagger-ui/**`。
- 所有控制器加 `@Tag`、`@Operation`。

## 已知局限

- 接口文档公开时，任何人都能看到接口清单和字段。仓库本身是公开的，这不引入新的暴露；真正要保护的是接口背后的数据，由认证和权限负责。
- 摘要是中文，Swagger UI 的界面文字是英文。

# 0001 MyBatis-Plus 在 Spring Boot 4.1 上的兼容性

- 状态：已采纳
- 日期：2026-12-07（M0）

## 背景

`ARCHITECTURE.md` 第 3 节和第 15 节把"MyBatis-Plus 是否兼容 Spring Boot 4"列为 M0 必须确认的风险，
备选方案是改用 MyBatis 官方 starter。Spring Boot 4 升级了 Spring Framework 7，
并把默认 JSON 库换成了 Jackson 3（包名 `tools.jackson`），这两处都可能影响 MyBatis-Plus。

## 决策

**采用 MyBatis-Plus，不回退到 MyBatis 官方 starter。** 接口层和表结构不受影响。

使用的坐标（见 `server/pom.xml`）：

| 依赖 | 版本 | 说明 |
|---|---|---|
| `com.baomidou:mybatis-plus-spring-boot4-starter` | 3.5.19 | 专为 Boot 4 发布的 starter，Boot 3 的 starter 不能用 |
| `com.baomidou:mybatis-plus-jsqlparser` | 3.5.19 | 分页等 SQL 解析插件，3.5.9 起从主包拆出，**需要单独引入** |
| `org.mybatis:mybatis-spring`（传递） | 4.1.0 | 由 starter 带入 |

运行环境：Java 25（Temurin 25.0.5）、Spring Boot 4.1.3、PostgreSQL 18.7 + pgvector 0.8.7。

## 验证

`MybatisPlusCompatibilityTest`（Testcontainers 启动真实 PostgreSQL）9 项通过：

| 能力 | 结果 |
|---|---|
| `@Mapper` 接口被 Boot 自动扫描，无需 `@MapperScan` | 通过 |
| `BaseMapper` 增删改查、`IdType.AUTO` 回填 identity 主键 | 通过 |
| 驼峰 ↔ 下划线映射；`timestamptz` ↔ `OffsetDateTime` | 通过 |
| 为 null 的字段不参与 INSERT，使用库默认值（`enabled`、`system_role`） | 通过 |
| 逻辑删除（`knowledge_base.deleted`）：`deleteById` 变为 UPDATE，查询自动过滤 | 通过 |
| 分页（`PaginationInnerInterceptor` + PostgreSQL 方言），总数与分页切片正确 | 通过 |
| `BlockAttackInnerInterceptor` 拦截无条件的 DELETE / UPDATE | 通过 |
| Wrapper 的值以参数绑定，`frank' OR '1'='1` 不会注入 | 通过 |
| `bigint[]` 列（`conversation.kb_ids`）读写 | 通过，使用 MyBatis 自带 `ArrayTypeHandler` |
| `jsonb` 列（`message.citations`）读写 | **需要自定义处理器**，见下 |

## 兼容性问题与处理

### jsonb 写入失败

Boot 4 的 classpath 里只有 Jackson 3，没有 Jackson 2。MyBatis-Plus 3.5.19 同时提供两个处理器：

- `JacksonTypeHandler`：依赖 Jackson 2（`com.fasterxml`），在 Boot 4 上不可用。
- `Jackson3TypeHandler`：依赖 Jackson 3（`tools.jackson`），**应当使用这个**。

但直接使用 `Jackson3TypeHandler` 写 `jsonb` 列仍然失败：

```
ERROR: column "citations" is of type jsonb but expression is of type character varying
```

原因是它继承 `BaseTypeHandler`，用 `setString` 绑定参数，PostgreSQL 不会把 `varchar` 隐式转成 `jsonb`。
这是 PostgreSQL 与该处理器之间的问题，与 Boot 4 无关，Boot 3 上用 `JacksonTypeHandler` 同样会遇到。

**处理**：新增 `common/mybatis/JsonbTypeHandler`，继承 `Jackson3TypeHandler`，
只重写 `setNonNullParameter`，用 `PGobject`（`type = "jsonb"`）绑定。
实体上这样使用：

```java
@TableName(value = "message", autoResultMap = true)   // autoResultMap 必须开启，否则查询时不会走类型处理器
public class Message {
    @TableField(typeHandler = JsonbTypeHandler.class)
    private List<Citation> citations;
}
```

涉及的列：`message.citations`、`eval_run.config`、`eval_run.metrics`。

### 备选方案

| 方案 | 不采用的原因 |
|---|---|
| JDBC URL 加 `stringtype=unspecified` | 对所有字符串参数生效，削弱类型检查，影响面远大于需要 |
| SQL 中写 `#{citations}::jsonb` | 每处 SQL 都要记得写，且 BaseMapper 的自动 SQL 无法加转换 |
| 回退到 MyBatis 官方 starter | MyBatis-Plus 的主要能力（BaseMapper、Wrapper、逻辑删除、分页）全部可用，没有理由放弃 |

## 后果

- 引入 `mybatis-plus-jsqlparser` 后，传递带入 `jsqlparser 5.4`；MyBatis-Plus 版本由 `pom.xml` 中的 `mybatis-plus.version` 统一管理。
- PostgreSQL 驱动从 `runtime` 改为 `compile` 范围，因为 `JsonbTypeHandler` 直接引用 `PGobject`。
- 所有 `jsonb` 字段必须用 `JsonbTypeHandler`，所有实体涉及 `jsonb` 或 `bigint[]` 时必须开启 `autoResultMap`。
- 升级 Spring Boot 小版本时，重新运行 `MybatisPlusCompatibilityTest` 即可发现回归。
- 本次未验证：`Jackson3TypeHandler` 使用的是自带的 `ObjectMapper`，而不是 Boot 配置的那个。目前 `jsonb` 内容只是简单的 Map / List，不受影响；
  若后续需要统一日期格式等序列化规则，调用 `Jackson3TypeHandler.setObjectMapper(...)` 注入即可。

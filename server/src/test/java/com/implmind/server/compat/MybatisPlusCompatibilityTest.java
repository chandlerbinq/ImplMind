package com.implmind.server.compat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.implmind.server.TestcontainersConfiguration;
import com.implmind.server.common.mybatis.JsonbTypeHandler;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.type.ArrayTypeHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * M0 验证：MyBatis-Plus 3.5.19（{@code mybatis-plus-spring-boot4-starter}）在 Spring Boot 4.1.3 + Java 25
 * 上可用。
 *
 * <p>覆盖后续阶段会用到的能力：主键回填、timestamptz、逻辑删除、分页、全表操作拦截、jsonb、bigint[]、参数化。 结论记录在
 * docs/adr/0001-mybatis-plus-on-spring-boot-4.md。
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@Transactional
class MybatisPlusCompatibilityTest {

  @Autowired UserMapper users;
  @Autowired KbMapper kbs;
  @Autowired ConversationMapper conversations;
  @Autowired MessageMapper messages;
  @Autowired JdbcTemplate jdbc;

  // ---------- 基础 CRUD ----------

  @Test
  void insertFillsGeneratedIdAndSelectByIdMapsTimestamptzAndDefaults() {
    UserRow user = newUser("alice");
    assertThat(users.insert(user)).isEqualTo(1);
    assertThat(user.id).isNotNull().isPositive();

    UserRow loaded = users.selectById(user.id);
    assertThat(loaded.username).isEqualTo("alice");
    assertThat(loaded.displayName).isEqualTo("Alice"); // 驼峰 ↔ 下划线
    assertThat(loaded.enabled).isTrue(); // 为 null 的字段不参与 INSERT，使用库默认值
    assertThat(loaded.systemRole).isEqualTo("MEMBER");
    assertThat(loaded.createdAt).isInstanceOf(OffsetDateTime.class).isNotNull();
    assertThat(loaded.updatedAt).isNull();
  }

  @Test
  void updateByIdTriggersUpdatedAt() {
    UserRow user = newUser("bob");
    users.insert(user);

    UserRow patch = new UserRow();
    patch.id = user.id;
    patch.displayName = "Bob 2";
    assertThat(users.updateById(patch)).isEqualTo(1);

    assertThat(users.selectById(user.id).updatedAt).isNotNull();
  }

  // ---------- 逻辑删除 ----------

  @Test
  void deleteByIdOnTableWithDeletedColumnIsSoftDelete() {
    UserRow owner = newUser("carol");
    users.insert(owner);
    KbRow kb = new KbRow();
    kb.name = "kb";
    kb.createdBy = owner.id;
    kbs.insert(kb);

    assertThat(kbs.deleteById(kb.id)).isEqualTo(1);

    assertThat(kbs.selectById(kb.id)).as("逻辑删除后查询不到").isNull();
    Boolean flag =
        jdbc.queryForObject(
            "SELECT deleted FROM knowledge_base WHERE id = ?", Boolean.class, kb.id);
    assertThat(flag).as("行仍在库中，deleted=true").isTrue();
  }

  // ---------- 分页（依赖 mybatis-plus-jsqlparser） ----------

  @Test
  void paginationReturnsTotalAndPageSlice() {
    for (int i = 0; i < 5; i++) {
      users.insert(newUser("page-" + i));
    }
    IPage<UserRow> page =
        users.selectPage(
            new Page<>(2, 2),
            new LambdaQueryWrapper<UserRow>()
                .likeRight(UserRow::getUsername, "page-")
                .orderByAsc(UserRow::getUsername));

    assertThat(page.getTotal()).isEqualTo(5);
    assertThat(page.getRecords()).extracting(r -> r.username).containsExactly("page-2", "page-3");
  }

  // ---------- 安全 ----------

  @Test
  void blockAttackInterceptorRejectsUnconditionalDelete() {
    users.insert(newUser("dave"));
    assertThatThrownBy(() -> users.delete(new LambdaQueryWrapper<>()))
        .hasMessageContaining("Prohibition of full table deletion");
  }

  @Test
  void blockAttackInterceptorRejectsUnconditionalUpdate() {
    users.insert(newUser("erin"));
    UserRow patch = new UserRow();
    patch.displayName = "x";
    assertThatThrownBy(() -> users.update(patch, new LambdaUpdateWrapper<>()))
        .hasMessageContaining("Prohibition of table update operation");
  }

  @Test
  void wrapperValuesAreBoundAsParametersNotConcatenated() {
    users.insert(newUser("frank"));
    String injection = "frank' OR '1'='1";
    List<UserRow> hit =
        users.selectList(new LambdaQueryWrapper<UserRow>().eq(UserRow::getUsername, injection));
    assertThat(hit).isEmpty();
  }

  // ---------- PostgreSQL 特有类型 ----------

  @Test
  void jsonbRoundTripsWithJsonbTypeHandler() {
    UserRow user = newUser("grace");
    users.insert(user);
    ConversationRow conv = newConversation(user.id, new Long[] {1L});
    conversations.insert(conv);

    MessageRow msg = new MessageRow();
    msg.conversationId = conv.id;
    msg.role = "assistant";
    msg.content = "answer";
    msg.citations = List.of(Map.of("index", 1, "docName", "部署手册.pdf", "pageNo", 12));
    messages.insert(msg);

    MessageRow loaded = messages.selectById(msg.id);
    assertThat(loaded.citations).hasSize(1);
    assertThat(loaded.citations.get(0))
        .containsEntry("docName", "部署手册.pdf")
        .containsEntry("pageNo", 12);

    String dbType =
        jdbc.queryForObject(
            "SELECT pg_typeof(citations)::text FROM message WHERE id = ?", String.class, msg.id);
    assertThat(dbType).isEqualTo("jsonb");
  }

  @Test
  void bigintArrayRoundTripsWithArrayTypeHandler() {
    UserRow user = newUser("heidi");
    users.insert(user);
    ConversationRow conv = newConversation(user.id, new Long[] {3L, 5L, 8L});
    conversations.insert(conv);

    ConversationRow loaded = conversations.selectById(conv.id);
    assertThat(loaded.kbIds).containsExactly(3L, 5L, 8L);
  }

  // ---------- 测试用实体与 Mapper ----------

  private static UserRow newUser(String username) {
    UserRow u = new UserRow();
    u.username = username;
    u.passwordHash = "x";
    u.displayName = username.substring(0, 1).toUpperCase() + username.substring(1);
    return u;
  }

  private static ConversationRow newConversation(Long userId, Long[] kbIds) {
    ConversationRow c = new ConversationRow();
    c.userId = userId;
    c.kbIds = kbIds;
    return c;
  }

  @TableName("sys_user")
  public static class UserRow {
    @TableId(type = IdType.AUTO)
    public Long id;

    public String username;
    public String passwordHash;
    public String displayName;
    public String systemRole;
    public Boolean enabled;
    public OffsetDateTime createdAt;
    public OffsetDateTime updatedAt;

    public String getUsername() {
      return username;
    }
  }

  @TableName("knowledge_base")
  public static class KbRow {
    @TableId(type = IdType.AUTO)
    public Long id;

    public String name;
    public Long createdBy;
    public Boolean deleted;
  }

  @TableName(value = "conversation", autoResultMap = true)
  public static class ConversationRow {
    @TableId(type = IdType.AUTO)
    public Long id;

    public Long userId;

    @TableField(typeHandler = ArrayTypeHandler.class)
    public Long[] kbIds;
  }

  @TableName(value = "message", autoResultMap = true)
  public static class MessageRow {
    @TableId(type = IdType.AUTO)
    public Long id;

    public Long conversationId;
    public String role;
    public String content;

    @TableField(typeHandler = JsonbTypeHandler.class)
    public List<Map<String, Object>> citations;
  }

  @Mapper
  public interface UserMapper extends BaseMapper<UserRow> {}

  @Mapper
  public interface KbMapper extends BaseMapper<KbRow> {}

  @Mapper
  public interface ConversationMapper extends BaseMapper<ConversationRow> {}

  @Mapper
  public interface MessageMapper extends BaseMapper<MessageRow> {}
}

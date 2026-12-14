-- Python 服务专用的数据库角色（docs/adr/0014-python-database-role.md）。
-- 只授予 Python 实际用到的权限；其余表（用户、会话、消息、反馈、评测、迁移历史）一律不授权。
-- 以后新增 Python 要访问的表或列，必须由新的迁移脚本显式授权，这里不使用 ALTER DEFAULT PRIVILEGES。
--
-- 角色是集群级的：同一个集群里的另一个库再执行本脚本时，角色已经存在，只重新授权。
-- 创建时是 NOLOGIN 且没有口令：在 Java 启动时按 AI_DB_PASSWORD 同步口令之前，谁也登录不了。

DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'implmind_ai') THEN
    CREATE ROLE implmind_ai
      NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT;
  END IF;
END
$$;

GRANT USAGE ON SCHEMA public TO implmind_ai;

-- 切片：入库写入、重新入库和删除时清理、检索。没有 UPDATE：重新入库是先删后插。
GRANT SELECT, INSERT, DELETE ON chunk TO implmind_ai;

-- 文档：读文件信息；只写处理状态、切片数和失败原因。
GRANT SELECT ON document TO implmind_ai;
GRANT UPDATE (status, chunk_count, error_msg) ON document TO implmind_ai;

-- 入库任务：认领并记录结果。published_at 是 Java 补偿投递用的，不给。
GRANT SELECT ON ingest_task TO implmind_ai;
GRANT UPDATE (status, attempts, started_at, finished_at, error_msg) ON ingest_task TO implmind_ai;

-- 知识库：检索时过滤已删除的库。
GRANT SELECT ON knowledge_base TO implmind_ai;

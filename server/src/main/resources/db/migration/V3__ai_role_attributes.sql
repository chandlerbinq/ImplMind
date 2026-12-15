-- 无论角色是谁创建的，都把 Python 专用角色的属性收回到最小（docs/adr/0016-m2-review-fixes.md S7）。
--
-- V2 只在角色不存在时才用这些属性创建它。如果运维预先把它建成了宽权限的角色
-- （SUPERUSER、BYPASSRLS……），V2 只会授权、不会收回，"受限角色"就名不副实。
-- 这里不改 LOGIN 和口令：口令由 Java 启动时按 AI_DB_PASSWORD 同步（ADR 0014）。
-- V2 已经在开发库执行过，Flyway 不允许改已执行的脚本，所以是新的版本。

ALTER ROLE implmind_ai NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT;

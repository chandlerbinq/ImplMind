#!/usr/bin/env bash
# M2 冒烟：用真实的 Java、Python 和真实的 Embedding / 大模型接口走一遍完整流程（scripts/smoke_m2.py）。
#
# 为了不碰开发数据：用独立的数据库 implmind_smoke、独立的 Redis Stream、独立的上传目录，
# 跑完（无论成败）都清理。会调用真实的模型接口，产生少量费用。
#
# 前置：`docker compose --profile infra up -d` 已经启动；.env 里填好了模型相关的密钥。
# 用法：scripts/smoke-m2.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SMOKE_DIR="${SMOKE_DIR:-/data/appdata/implmind/smoke}"
LOG_DIR="$SMOKE_DIR/logs"
DB="implmind_smoke"
STREAM="implmind:smoke"
PIDS=()

[[ -f "$ROOT/.env" ]] || { echo "找不到 $ROOT/.env，请先运行 scripts/init-dev.sh" >&2; exit 1; }

# 只读取需要的变量，不 source 整个 .env（原因见 scripts/run-server.sh）
env_value() {
  grep -E "^$1=" "$ROOT/.env" | head -n1 | cut -d= -f2- | sed -E 's/[[:space:]]+#.*$//; s/[[:space:]]+$//' || true
}

port_free() {
  ! (ss -ltn 2>/dev/null | grep -q ":$1 ")
}
port_free 8080 || { echo "8080 端口已被占用，请先停掉那个进程" >&2; exit 1; }
port_free 8000 || { echo "8000 端口已被占用，请先停掉那个进程" >&2; exit 1; }

psql_admin() {
  docker exec implmind-postgres psql -U "$(env_value POSTGRES_USER)" -d postgres -v ON_ERROR_STOP=1 "$@"
}

# 清理 Redis 里本次冒烟留下的东西：Stream，以及按用户 id 编号的缓存和计数
# （冒烟库里的用户 id 与开发库重叠，不清理的话会互相读到对方的缓存）
redis_cleanup() {
  REDISCLI_AUTH="$(env_value REDIS_PASSWORD)" docker exec -e REDISCLI_AUTH implmind-redis sh -c "
    redis-cli DEL '$STREAM' >/dev/null
    for pattern in 'kbacc*' 'chat:*'; do
      redis-cli --scan --pattern \"\$pattern\" | xargs -r redis-cli DEL >/dev/null
    done" >/dev/null 2>&1 || true
}

cleanup() {
  local status=$?
  for pid in "${PIDS[@]:-}"; do
    [[ -n "$pid" ]] && kill -TERM -- "-$pid" 2>/dev/null || true
  done
  sleep 3
  for pid in "${PIDS[@]:-}"; do
    [[ -n "$pid" ]] && kill -KILL -- "-$pid" 2>/dev/null || true
  done
  psql_admin -q -c "DROP DATABASE IF EXISTS $DB WITH (FORCE)" >/dev/null 2>&1 || true
  redis_cleanup
  rm -rf "$SMOKE_DIR/uploads"
  if [[ $status -ne 0 ]]; then
    echo "--- 冒烟失败，各服务日志的最后几行（$LOG_DIR）---" >&2
    for f in java python-api python-worker; do
      echo "== $f" >&2
      tail -n 15 "$LOG_DIR/$f.log" 2>/dev/null | cut -c1-300 >&2 || true
    done
  fi
  exit $status
}
trap cleanup EXIT

mkdir -p "$LOG_DIR" "$SMOKE_DIR/uploads"
psql_admin -q -c "DROP DATABASE IF EXISTS $DB WITH (FORCE)" -c "CREATE DATABASE $DB" >/dev/null
redis_cleanup
echo "已准备独立的数据库 $DB、Stream $STREAM、上传目录 $SMOKE_DIR/uploads"

# Java 和 Python 要看到同一套覆盖：数据库、Stream、上传目录
export POSTGRES_DB="$DB" INGEST_STREAM="$STREAM" UPLOAD_DIR="$SMOKE_DIR/uploads"

start() { # 名称 目录 命令…
  local name="$1" dir="$2"
  shift 2
  (cd "$dir" && exec setsid "$@" >"$LOG_DIR/$name.log" 2>&1) &
  PIDS+=("$!")
}

start python-api "$ROOT/ai" uv run uvicorn app.main:create_app --factory --host 127.0.0.1 --port 8000
start python-worker "$ROOT/ai" uv run python -m app.ingest.run
start java "$ROOT" scripts/run-server.sh

python3 "$ROOT/scripts/smoke_m2.py"

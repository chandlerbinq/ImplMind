#!/usr/bin/env bash
# 初始化本地开发环境（可重复执行）：
#   1. 没有 .env 时由 .env.example 生成，权限 600
#   2. 创建运行数据目录（不入 Git）
#   3. 创建 deploy/.env -> ../.env 符号链接，让 docker compose 在 deploy/ 下能读到变量
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

if [[ ! -f .env ]]; then
  cp .env.example .env
  chmod 600 .env
  echo "已生成 .env，请填写其中标记 [必填] 的变量。"
fi

# 只读取 APPDATA_DIR，不 source 整个 .env（密码里可能有 shell 特殊字符）
# .env 里没有这一行时 grep 返回 1，在 set -e + pipefail 下会让脚本静默退出，所以加 || true 走默认值
appdata="$(grep -E '^APPDATA_DIR=' .env | head -n1 | cut -d= -f2- | sed -E 's/[[:space:]]+#.*$//; s/[[:space:]]+$//' || true)"
appdata="${appdata:-/data/appdata/implmind}"

mkdir -p "$appdata"/{postgres,redis,uploads,backup}
echo "数据目录：$appdata/{postgres,redis,uploads,backup}"

ln -sfn ../.env deploy/.env
echo "已链接 deploy/.env -> ../.env"

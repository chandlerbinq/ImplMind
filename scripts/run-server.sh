#!/usr/bin/env bash
# 在本机启动 implmind-server（开发用）。变量来自仓库根目录 .env，需要先 `docker compose --profile infra up -d`。
#
# 为什么不直接 `source .env`：.env 里有行内注释（KEY=value   # 说明）和可能含特殊字符的密码，
# source 会把它们当 shell 语法执行。这里逐行解析，只做字符串切分，不执行任何内容。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="${ENV_FILE:-$ROOT/.env}"

[[ -f "$ENV_FILE" ]] || { echo "找不到 $ENV_FILE，请先运行 scripts/init-dev.sh" >&2; exit 1; }

while IFS= read -r line || [[ -n "$line" ]]; do
  line="${line%$'\r'}"
  [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
  [[ "$line" =~ ^[[:space:]]*([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]] || continue
  key="${BASH_REMATCH[1]}"
  value="${BASH_REMATCH[2]}"
  # 先识别成对的引号，再处理注释：引号内的 " #" 是值的一部分，不是注释。
  # 规则与 docker compose、python-dotenv 一致：未加引号的值里，空白加 # 之后才是行内注释。
  if [[ "$value" =~ ^[[:space:]]*\"([^\"]*)\"([[:space:]]+#.*)?[[:space:]]*$ ]]; then
    value="${BASH_REMATCH[1]}"
  elif [[ "$value" =~ ^[[:space:]]*\'([^\']*)\'([[:space:]]+#.*)?[[:space:]]*$ ]]; then
    value="${BASH_REMATCH[1]}"
  else
    value="$(sed -E 's/[[:space:]]+#.*$//; s/^[[:space:]]+//; s/[[:space:]]+$//' <<<"$value")"
  fi
  # docker compose 会展开值里的 $name，而 python-dotenv 和本脚本不会：同一个口令，
  # 数据库容器按展开后的值初始化，Java 却用原值连接，认证失败且很难排查。直接拒绝，只报变量名。
  if [[ "$value" == *'$'* ]]; then
    echo "错误：$ENV_FILE 中 $key 的值含有 \$，各工具对它的解释不一致。请改用 openssl rand -hex 32 生成的值。" >&2
    exit 1
  fi
  # 已经存在的真实环境变量优先（与 docker compose、pydantic-settings 的规则一致）
  [[ -v "$key" ]] || export "$key=$value"
done <"$ENV_FILE"

# 工具链装在 /data/home/.sdkman（见 tech.md），非交互 shell 不会自动加载。
# SDKMAN 的初始化脚本会引用未定义的变量，与 set -u 不兼容，所以只在加载它的这一段关闭。
if [[ -f "${SDKMAN_DIR:-/data/home/.sdkman}/bin/sdkman-init.sh" ]]; then
  set +u
  # shellcheck disable=SC1091
  source "${SDKMAN_DIR:-/data/home/.sdkman}/bin/sdkman-init.sh"
  set -u
fi

cd "$ROOT/server"
exec mvn -B -ntp spring-boot:run

#!/usr/bin/env bash
# 只初始化本次开发部署的空库与独立主体（_sc / _op / _app）；标准输入送 SQL，不把口令写进日志或命令行。
# 数据库此时保持 0 张表，交由 route-init 以独立 schema 主体执行 InitializeRouteAuthority fresh-schema 与 register。
set -euo pipefail
if [[ ! "${GAME_NAMESPACE:-}" =~ ^[a-z][a-z0-9]{0,27}$ ]] || [[ "$GAME_NAMESPACE" =~ ^(mysql|sys|public)$ ]]; then
  echo "部署命名空间非法" >&2; exit 2
fi
for var in GAME_MYSQL_PASSWORD GAME_SQL_SCHEMA_PASSWORD GAME_SQL_OPERATOR_PASSWORD; do
  if [[ ! "${!var:-}" =~ ^[a-fA-F0-9]{64}$ ]]; then
    echo "开发夹具数据库口令 $var 必须为 openssl rand -hex 32 生成的 64 位十六进制值" >&2; exit 2
  fi
done
ready=false
for ((attempt=0; attempt<120; attempt++)); do
  if mysql --connect-timeout=2 -h tidb -P 4000 -u root -e 'SELECT 1' >/dev/null 2>&1; then
    ready=true; break
  fi
  sleep 2
done
[[ "$ready" == true ]] || { echo "TiDB SQL 未在预算内就绪" >&2; exit 1; }
mysql --connect-timeout=3 -h tidb -P 4000 -u root <<SQL
CREATE DATABASE IF NOT EXISTS \`$GAME_NAMESPACE\` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
CREATE USER IF NOT EXISTS '${GAME_NAMESPACE}_sc'@'%' IDENTIFIED BY '$GAME_SQL_SCHEMA_PASSWORD';
ALTER USER '${GAME_NAMESPACE}_sc'@'%' IDENTIFIED BY '$GAME_SQL_SCHEMA_PASSWORD';
GRANT ALL PRIVILEGES ON \`$GAME_NAMESPACE\`.* TO '${GAME_NAMESPACE}_sc'@'%';
CREATE USER IF NOT EXISTS '${GAME_NAMESPACE}_op'@'%' IDENTIFIED BY '$GAME_SQL_OPERATOR_PASSWORD';
ALTER USER '${GAME_NAMESPACE}_op'@'%' IDENTIFIED BY '$GAME_SQL_OPERATOR_PASSWORD';
GRANT ALL PRIVILEGES ON \`$GAME_NAMESPACE\`.* TO '${GAME_NAMESPACE}_op'@'%';
CREATE USER IF NOT EXISTS '${GAME_NAMESPACE}_app'@'%' IDENTIFIED BY '$GAME_MYSQL_PASSWORD';
ALTER USER '${GAME_NAMESPACE}_app'@'%' IDENTIFIED BY '$GAME_MYSQL_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON \`$GAME_NAMESPACE\`.* TO '${GAME_NAMESPACE}_app'@'%';
SET GLOBAL tidb_txn_mode='pessimistic';
SET GLOBAL tidb_enable_check_constraint=ON;
SQL
echo "TiDB 开发库与三权账号已就绪"

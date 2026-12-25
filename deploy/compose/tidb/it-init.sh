#!/usr/bin/env bash
# 集成测试专用 TiDB 就绪与一次性口令初始化（不入库、不打印口令）。
set -euo pipefail
if [[ ! "${GAME_MYSQL_PASSWORD:-}" =~ ^[a-fA-F0-9]{64}$ ]]; then
  echo "TiDB IT password must be a 64-char hex string from openssl rand -hex 32" >&2
  exit 2
fi
ready=false
for ((attempt=0; attempt<120; attempt++)); do
  if mysql --connect-timeout=2 -h tidb -P 4000 -u root -e 'SELECT 1' >/dev/null 2>&1 \
     || mysql --connect-timeout=2 -h tidb -P 4000 -u root -p"$GAME_MYSQL_PASSWORD" -e 'SELECT 1' >/dev/null 2>&1; then
    ready=true
    break
  fi
  sleep 2
done
[[ "$ready" == true ]] || { echo "TiDB SQL not ready within timeout" >&2; exit 1; }
if mysql --connect-timeout=3 -h tidb -P 4000 -u root -e 'SELECT 1' >/dev/null 2>&1; then
  mysql --connect-timeout=3 -h tidb -P 4000 -u root <<SQL
CREATE DATABASE IF NOT EXISTS test CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
SET GLOBAL tidb_txn_mode='pessimistic';
SET GLOBAL tidb_enable_check_constraint=ON;
ALTER USER 'root'@'%' IDENTIFIED BY '$GAME_MYSQL_PASSWORD';
FLUSH PRIVILEGES;
SQL
fi
mysql --connect-timeout=3 -h tidb -P 4000 -u root -p"$GAME_MYSQL_PASSWORD" \
  -e 'SELECT VERSION(), @@tidb_dml_max_execution_time, @@tidb_txn_mode, @@tidb_read_consistency;'

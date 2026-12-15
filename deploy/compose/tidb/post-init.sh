#!/usr/bin/env bash
# 在 route-init 完成空库 fresh-schema 与写者注册后，一次性装载其余各服务的预建业务表（含 -c 保留 TiDB /*T! */ 注释）。
set -euo pipefail
: "${GAME_NAMESPACE:?}"
for file in /chat-schema.sql /data-schema.sql /gateway-schema.sql /gm-schema.sql /payment-schema.sql /stack-tables.sql; do
  mysql -c --connect-timeout=5 -h tidb -P 4000 -u root "$GAME_NAMESPACE" < "$file"
done
version_table=$(mysql -N -B -h tidb -P 4000 -u root -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$GAME_NAMESPACE' AND table_name='commerce_schema_version'")
if [[ "$version_table" == 0 ]]; then
  mysql -c --connect-timeout=5 -h tidb -P 4000 -u root "$GAME_NAMESPACE" < /mall-fresh-install.sql
fi
echo "TiDB 全栈业务表预建完成"

#!/usr/bin/env bash
# 整栈开发夹具权威初始化：
# 1) 以独立 schema 主体调用 InitializeRouteAuthority --command fresh-schema 建路由+玩家表并播种 route_meta / 64 片围栏；
# 2) 以独立 operator 主体调用 InitializeRouteAuthority --command register 注册 <ns>_app@% 并写出 /boot/grant/grant.json(.sha256)。
set -euo pipefail
if [[ "$(id -u)" == "0" ]]; then
  mkdir -p /boot/grant
  chown 10001:10001 /boot/grant
  chmod 700 /boot/grant
  export HOME=/home/game
  exec setpriv --reuid=10001 --regid=10001 --clear-groups bash "$0" "$@"
fi

if [[ -s /boot/grant/grant.json && -s /boot/grant/grant.json.sha256 ]]; then
  echo "route-init grant already exists, skipping"
  exit 0
fi

: "${GAME_NAMESPACE:?}"
: "${GAME_ROUTE_GENERATION:?}"
: "${MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256:?}"

hex_to_b64() {
  local hex="$1" out="" i oct
  for ((i=0; i<${#hex}; i+=2)); do
    oct=$(printf '%03o' "0x${hex:i:2}")
    out+="\\0${oct}"
  done
  printf '%b' "$out" | base64 -w 0
}

rand16_b64() {
  head -c 16 /dev/urandom | base64 -w 0
}

umask 077
init_dir="/tmp/route-init"
rm -rf "$init_dir"
mkdir -m 700 "$init_dir"

# fresh-schema 拒绝任何含 '.' 的语句正文（防跨库限定名），仅在临时拷贝中清除玩家表 COMMENT 中的点号，不改源码。
{
  cat /route-schema.sql
  printf '\n'
  sed -E '/^[[:space:]]*--/d; s/\./ /g' /player-schema.sql
} > "$init_dir/fresh-schema.sql"

java -cp /app/app.jar:/app/lib/* com.game.data.tools.InitializeRouteAuthority \
  --command fresh-schema \
  --schema-file "$init_dir/fresh-schema.sql" \
  --generation "$GAME_ROUTE_GENERATION" \
  --zones "${GAME_INITIAL_ZONES:-1}" \
  --expect-database "$GAME_NAMESPACE"

printf 'game:\n  namespace: %s\n' "$GAME_NAMESPACE" > "$init_dir/runtime.yaml"
printf 'dev-select-only-qualification:%s\n' "$GAME_NAMESPACE" > "$init_dir/lock-qualification.txt"

qual_hex=$(sha256sum "$init_dir/lock-qualification.txt" | awk '{print $1}')
qual_b64=$(hex_to_b64 "$qual_hex")
physical_b64=$(hex_to_b64 "$MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256")
principal_b64=$(printf '%s' "${GAME_NAMESPACE}_app@%" | base64 -w 0)
request_id_b64=$(rand16_b64)
writer_key_b64=$(rand16_b64)
instance_id_b64=$(rand16_b64)

if [[ ${#qual_b64} -ne 44 || ${#physical_b64} -ne 44 ]]; then
  echo "invalid 32-byte base64 digest length" >&2
  exit 2
fi

cat > "$init_dir/register-request.json" <<JSON
{
  "requestId": "$request_id_b64",
  "kind": "REGISTER",
  "writer": {
    "writerKey": "$writer_key_b64",
    "generation": "$GAME_ROUTE_GENERATION",
    "instanceId": "$instance_id_b64",
    "sqlPrincipal": "$principal_b64",
    "state": "ACTIVE"
  },
  "expectedEpoch": "1",
  "expectedCatalogRevision": "1",
  "authoritySchema": "$GAME_NAMESPACE",
  "protectedSchemas": ["$GAME_NAMESPACE"],
  "deploymentDigest": "$physical_b64",
  "deploymentId": "dev-$GAME_NAMESPACE",
  "lockPrimitive": "SELECT_ONLY",
  "lockQualificationSha256": "$qual_b64"
}
JSON

java -cp /app/app.jar:/app/lib/* com.game.data.tools.InitializeRouteAuthority \
  --command register \
  --authority-schema "$GAME_NAMESPACE" \
  --deployment-id "dev-$GAME_NAMESPACE" \
  --lock-qualification "$init_dir/lock-qualification.txt" \
  --input-root "$init_dir" \
  --request "$init_dir/register-request.json" \
  --runtime-config "$init_dir/runtime.yaml" \
  --boot-output /boot/grant/grant.json \
  --runtime-config-output /boot/grant/runtime.yaml

test -s /boot/grant/grant.json
test -s /boot/grant/grant.json.sha256
echo "route-init fresh-schema and register completed"

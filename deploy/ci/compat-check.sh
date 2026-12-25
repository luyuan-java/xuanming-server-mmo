#!/usr/bin/env bash
# 拿基点提交与当前工作树比两道兼容性（docs/porting/deploy-ci-spec.md §4.3）：
#   1. 角色存档的字段台账只许往后追加，已登记的世代一个字节都不许改；
#   2. 客户端协议面没有「没放行的破坏性改动」。上线前要放行，把失败时打印的那一行连同理由写进 contract/accepted-breaks.tsv。
# 用法：deploy/ci/compat-check.sh <基点提交>。基点取不到、任何一边编不出描述符都算失败，不当通过。
set -euo pipefail
cd "$(dirname "$0")/../.."
fail() {
  local text=${2//'%'/'%25'}
  text=${text//$'\r'/'%0D'}
  echo "::error title=$1::${text//$'\n'/'%0A'}"
  exit 1
}
base=$(git rev-parse --verify --quiet "${1:?usage: compat-check.sh <base commit>}^{commit}") || fail "compatibility base" "commit $1 is not available"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git archive "$base" | tar -x -C "$work"

./mvnw -B -ntp -q -pl game-contract-check,game-proto -am compile || fail "compatibility check" "the current tree does not compile"
./mvnw -B -ntp -q -f "$work/pom.xml" -pl game-proto -am compile || fail "compatibility check" "base $base does not compile"
protobuf=$(sed -n 's:.*<protobuf.version>\(.*\)</protobuf.version>.*:\1:p' pom.xml)
classpath="$PWD/game-contract-check/target/classes:$HOME/.m2/repository/com/google/protobuf/protobuf-java/$protobuf/protobuf-java-$protobuf.jar"

# 台账的首尾摘要钉在单测里；工具拿到空摘要会拒绝
ledger=game-player-store/src/test/resources/persistent-schema
pin() { sed -n "s/.* $2 = \"\([0-9a-f]\{64\}\)\";.*/\1/p" "$1/game-player-store/src/test/java/com/game/player/store/PlayerStateSchemaLedgerTest.java"; }
if ! java -cp "$classpath" com.game.contract.check.persist.PersistentSchemaTool prefix \
    --baseline "$work/$ledger" --candidate "$ledger" --genesis "$(pin . GENESIS_SHA256)" \
    --baseline-head "$(pin "$work" HEAD_SHA256)" --candidate-head "$(pin . HEAD_SHA256)" > "$work/ledger.txt" 2>&1; then
  fail "player state ledger" "registered generations of $ledger changed since $base: $(cat "$work/ledger.txt")"
fi

# 没有描述符的内部方法清单是 2026-12-25 才入库的：更早的基点用当前这份，对不上时工具拒绝，不会放过
external="$work/contract/external-methods.tsv"
[[ -f "$external" ]] || external=contract/external-methods.tsv
ids=game-proto/src/main/resources/contract/message_id.txt
compare() {
  java -cp "$classpath" com.game.contract.check.ContractCheck \
    --old-desc "$work/game-proto/target/classes/contract/contract.desc" --new-desc game-proto/target/classes/contract/contract.desc \
    --old-ids "$work/$ids" --new-ids "$ids" \
    --old-source "$work/contract/SOURCE.properties" --new-source contract/SOURCE.properties \
    --old-external "$external" --new-external contract/external-methods.tsv "$@" > "$work/report.txt" 2>&1
}
result=0
compare || result=$?
if (( result == 1 )); then
  # 放行行绑定两个契约面的摘要：清单里留着以前的行，这里只取当前这一对的
  pair="$(sed -n 's/^old=//p' "$work/report.txt")"$'\t'"$(sed -n 's/^new=//p' "$work/report.txt")"
  grep -F "$pair" contract/accepted-breaks.tsv > "$work/accepted.tsv" || true
  if [[ -s "$work/accepted.tsv" ]]; then
    result=0
    compare --accepted "$work/accepted.tsv" || result=$?
  fi
fi
cat "$work/report.txt"
case $result in
  0) ;;
  1) fail "client contract" "$(printf 'breaking changes since %s; to accept, append to contract/accepted-breaks.tsv (tab separated):\n' "$base"
       awk -F'\t' -v pair="$pair" '$1 == "BREAK" && $NF !~ /^ACCEPTED: / {print pair "\t" $4 "\t<reason> " $2 " " $3}
         $1 == "ERROR" {print "cannot be accepted: " $2 " " $3}' "$work/report.txt")" ;;
  *) fail "client contract" "the check refused its input: $(tail -n 3 "$work/report.txt")" ;;
esac
echo "COMPATIBLE base=$base"

#!/usr/bin/env sh
# 고객사(티켓팅 서비스) 서비스 키를 발급·교체·회수한다. BTS에는 키의 SHA-256 해시만 넘긴다.
#
#   ./service-key.sh issue  <서비스ID>   새 키 발급. 원문은 이때 한 번만 출력된다. 이미 키가 1개면 교체용 두 번째 키가 된다.
#   ./service-key.sh retire <서비스ID>   교체 완료: 키가 2개일 때 이전 키(먼저 발급한 키)를 지운다.
#   ./service-key.sh remove <서비스ID>   연동 종료: 그 서비스의 키를 모두 지운다.
#   ./service-key.sh list               서비스별 키 개수와 해시 앞 12자리
#
# 바꾼 뒤에는 BTS를 다시 띄워야 적용된다: docker compose up -d bts
# 목록은 deploy/service-keys(커밋하지 않음)에 "서비스ID 해시" 한 줄씩 저장하고, deploy/.env의 BTS_API_KEY_HASHES를 다시 쓴다.
set -eu
cd "$(dirname "$0")"
umask 077
store=service-keys
[ -e .env ] || { echo "deploy/.env가 없습니다. ./generate-secrets.sh를 먼저 실행하세요." >&2; exit 1; }
touch "$store"

usage() { sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 1; }
count() { awk -v id="$1" '$1 == id' "$store" | wc -l | tr -d ' '; }

write_env() {
  json=$(awk '
    { if (!($1 in seen)) { seen[$1] = 1; order[++n] = $1 } hashes[$1] = hashes[$1] (hashes[$1] == "" ? "" : ",") "\"" $2 "\"" }
    END { printf "{"; for (i = 1; i <= n; i++) printf "%s\"%s\":[%s]", (i > 1 ? "," : ""), order[i], hashes[order[i]]; printf "}" }
  ' "$store")
  grep -v '^BTS_API_KEY_HASHES=' .env > .env.tmp || true
  printf "BTS_API_KEY_HASHES='%s'\n" "$json" >> .env.tmp
  mv .env.tmp .env
}

[ $# -ge 1 ] || usage
command=$1
if [ "$command" = list ]; then
  if [ ! -s "$store" ]; then echo "발급한 서비스 키가 없습니다."; exit 0; fi
  awk '{ printf "%-40s %s...\n", $1, substr($2, 1, 12) }' "$store"
  exit 0
fi
[ $# -eq 2 ] || usage
id=$2
# BTS는 서비스 ID를 50자 이하로 받는다. 설정 JSON과 셸에 안전한 문자만 허용한다.
if ! printf '%s' "$id" | grep -Eq '^[A-Za-z0-9][A-Za-z0-9._-]{0,49}$'; then
  echo "서비스 ID는 영문·숫자로 시작하고 영문·숫자·. _ -만 쓸 수 있습니다(50자 이하)." >&2; exit 1
fi

case "$command" in
  issue)
    if [ "$(count "$id")" -ge 2 ]; then
      echo "$id의 키가 이미 2개입니다(교체 중). 고객사가 새 키로 바꾼 뒤 ./service-key.sh retire $id 를 먼저 실행하세요." >&2; exit 1
    fi
    key=$(openssl rand -hex 32)
    hash=$(printf '%s' "$key" | sha256sum | cut -d' ' -f1)
    echo "$id $hash" >> "$store"
    write_env
    echo "서비스 ID: $id"
    echo "서비스 키 (고객사에 안전하게 전달, 다시 출력되지 않습니다): $key"
    if [ "$(count "$id")" -eq 2 ]; then
      echo "교체용 키입니다. 이전 키도 계속 동작합니다. 고객사가 바꾼 뒤 ./service-key.sh retire $id"
    fi
    ;;
  retire)
    if [ "$(count "$id")" -ne 2 ]; then echo "$id의 키가 2개일 때만 이전 키를 지울 수 있습니다." >&2; exit 1; fi
    awk -v id="$id" '$1 == id && !done { done = 1; next } { print }' "$store" > "$store.tmp" && mv "$store.tmp" "$store"
    write_env
    echo "$id의 이전 키를 지웠습니다."
    ;;
  remove)
    if [ "$(count "$id")" -eq 0 ]; then echo "$id의 키가 없습니다." >&2; exit 1; fi
    awk -v id="$id" '$1 != id' "$store" > "$store.tmp" && mv "$store.tmp" "$store"
    write_env
    echo "$id의 키를 모두 지웠습니다. BTS에 저장된 이 서비스의 데이터는 그대로 남습니다."
    ;;
  *) usage ;;
esac
echo "적용: docker compose up -d bts"

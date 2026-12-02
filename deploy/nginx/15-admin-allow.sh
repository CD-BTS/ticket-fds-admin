#!/bin/sh
# ADMIN_ALLOW_IPS(쉼표·공백 구분 IP/CIDR)로 관리자 화면 접근 목록을 만든다. 마지막은 항상 deny all.
# 값은 IP/CIDR 형식만 받는다. 다른 문자가 섞이면 nginx 설정에 들어가지 않도록 기동을 멈춘다.
set -eu
out=/etc/nginx/admin-allow.inc
: > "$out"
for entry in $(printf '%s' "${ADMIN_ALLOW_IPS:-}" | tr ',' ' '); do
  if ! printf '%s' "$entry" | grep -Eq '^([0-9]{1,3}(\.[0-9]{1,3}){3}|[0-9A-Fa-f:]*:[0-9A-Fa-f:.]*)(/[0-9]{1,3})?$'; then
    echo "ADMIN_ALLOW_IPS: IP 또는 CIDR이 아닌 값이 있습니다: $entry" >&2
    exit 1
  fi
  echo "allow $entry;" >> "$out"
done
echo "deny all;" >> "$out"
echo "admin allow list: $(grep -c '^allow' "$out") entries"

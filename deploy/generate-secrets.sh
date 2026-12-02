#!/usr/bin/env sh
# deploy/.env를 새 난수로 만든다. 이미 있으면 덮어쓰지 않는다.
#   ./generate-secrets.sh <API 도메인> <관리자 화면 도메인> [관리자 화면 접속 허용 IP, 쉼표 구분]
# 관리자 키 원문은 한 번만 화면에 출력되고 파일에는 해시만 저장된다. 출력된 키를 안전한 곳에 보관한다.
# 고객사 서비스 키는 여기서 만들지 않는다. 기동 후 ./service-key.sh issue <서비스ID>로 발급한다.
# 필요한 도구: openssl, sha256sum (Linux 기본, Windows는 Git Bash)
set -eu
cd "$(dirname "$0")"
if [ -e .env ]; then echo "deploy/.env가 이미 있습니다. 덮어쓰지 않습니다." >&2; exit 1; fi
if [ $# -lt 2 ]; then echo "사용법: $0 <API 도메인> <관리자 화면 도메인> [허용 IP]" >&2; exit 1; fi

rand() { openssl rand -hex 32; }
sha() { printf '%s' "$1" | sha256sum | cut -d' ' -f1; }

admin_key="$(rand)"
umask 077
cat > .env <<ENV
API_SERVER_NAME=$1
ADMIN_SERVER_NAME=$2
ADMIN_ALLOW_IPS=${3:-}
HTTP_PORT=80
HTTPS_PORT=443
ADMIN_PORT=8088
AI_REPO=../../ticket-fds-ai
BTS_DB_PASSWORD=$(rand)
BTS_DB_ROOT_PASSWORD=$(rand)
BTS_ADMIN_API_KEYS='[{"hash":"$(sha "$admin_key")","allServices":true,"services":[]}]'
BTS_PSEUDONYM_KEY=$(openssl rand -base64 32)
BTS_API_KEY_HASHES='{}'
ENV
echo "deploy/.env를 만들었습니다 (권한 600)."
echo "관리자 키 (관리자 화면 로그인용, 다시 출력되지 않습니다): $admin_key"
echo "BTS_PSEUDONYM_KEY는 바꾸면 기존 데이터와 일치하지 않습니다. deploy/.env를 DB 백업과 함께 보관하세요."
if [ -z "${3:-}" ]; then echo "ADMIN_ALLOW_IPS가 비어 있어 관리자 화면은 SSH 터널(127.0.0.1:8088)로만 접속할 수 있습니다." >&2; fi

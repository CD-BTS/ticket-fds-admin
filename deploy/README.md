# BTS 서비스 배포

BTS API, AI 서버, 관리자 화면을 한 서버에 Docker Compose로 띄우는 구성입니다.
티켓팅 서비스(고객사)는 이 구성에 들어가지 않습니다. 고객사는 자기 서버에서 BTS API를 HTTPS로 호출합니다.
시연용 Demo 티켓팅도 고객사 중 하나입니다([ticket-fds-demo-ticketing `deploy/`](https://github.com/CD-BTS/ticket-fds-demo-ticketing/tree/dev/deploy)).

```
고객사 서버 ──https://api.<도메인>──┐            (서비스 키, X-API-Key)
관리자 ─────https://admin.<도메인>──┤            (ADMIN_ALLOW_IPS, 관리자 키)
                                    ▼
                    proxy (nginx: TLS, 호스트 이름별 라우팅) ── 80/443
                     │ api   → bts (/api/v1/admin/은 404)
                     │ admin → admin-web (관리자 화면 + /api → bts)
                     ▼
     내부망: bts ──▶ bts-mysql
              └──▶ ai (인증 없음, BTS만 호출)
서버 127.0.0.1:8088 ──▶ admin-web (SSH 터널용)
```

| 망 | 컨테이너 | 외부 통신 |
|---|---|---|
| `edge` | proxy | 80/443 게시 |
| `internal` | proxy, bts, bts-mysql, ai, admin-web | **불가** (`internal: true`). BTS와 AI는 인터넷에 나가지 않습니다 |
| `admin` | admin-web | 127.0.0.1 포트 게시용 |

- 외부에 열리는 포트는 proxy의 80/443뿐입니다. 80은 https로 넘기기만 합니다.
- 등록하지 않은 호스트 이름이나 IP 주소로 들어온 요청은 응답하지 않습니다.
- API 주소에서는 `/api/v1/admin/`을 막습니다. 관리자 API는 접근 주소가 제한된 관리자 화면 주소로만 씁니다.

## 준비

- 서버: Ubuntu 24.04, vCPU 2개·RAM 4GB 이상(스왑 4GB 권장). 첫 빌드에서 Gradle, npm, AI 모델 학습을 함께 합니다.
- Docker Engine, Docker Compose v2 (`curl -fsSL https://get.docker.com | sh`)
- 두 저장소를 같은 상위 폴더에 체크아웃합니다. 다른 위치라면 `deploy/.env`의 `AI_REPO`를 바꿉니다.
  ```
  CD-BTS/
    ticket-fds-admin/   ← 이 저장소 (deploy/에서 실행)
    ticket-fds-ai/      ← 최종 모델(fds-if-v4.0.0)이 들어간 dev 이후 버전
  ```
- 도메인 하나에 하위 도메인 두 개를 이 서버 IP로 연결합니다(DNS A 레코드). 예: `api.example.com`, `admin.example.com`
- 방화벽(클라우드 콘솔의 방화벽 기능 사용. Docker가 게시한 포트는 서버 안의 ufw 규칙을 거치지 않습니다)

  | 포트 | 허용 |
  |---|---|
  | 22 | 운영자 IP |
  | 80 | 전체 (인증서 발급·갱신) |
  | 443 | 전체, 또는 고객사 서버 IP와 운영자 IP만 |

  서버를 Dual-stack(IPv4·IPv6)으로 만들었다면 IPv6 방화벽에도 80/443을 같은 기준으로 엽니다.

**AWS Lightsail 예 (현재 운영 서버):** Seoul 리전, Linux/Unix → OS Only → Ubuntu 24.04, 4GB 플랜.
- SSH 사용자는 `ubuntu`입니다. 아래 명령 중 `apt`, `certbot`, `docker`, `./generate-secrets.sh`, `./service-key.sh`는 `sudo`로 실행합니다.
- 인스턴스의 Networking 탭에서 Static IP를 붙이고(붙이지 않으면 재시작할 때 IP가 바뀜), IPv4·IPv6 Firewall에 HTTP(80)·HTTPS(443)를 추가합니다. 서버 안의 ufw는 꺼져 있습니다.
- 스왑이 없으므로 처음에 만듭니다.
  ```sh
  sudo fallocate -l 4G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
  echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
  ```
- 자동 스냅샷을 켜 둡니다. `deploy/.env`(특히 `BTS_PSEUDONYM_KEY`)가 서버에만 있으므로, 서버를 잃으면 스냅샷이 유일한 복구 수단입니다.

## 배포 절차

1. **비밀값 생성:** `deploy/.env`를 새 난수로 만듭니다. 이미 있으면 덮어쓰지 않습니다.
   ```sh
   cd deploy
   ./generate-secrets.sh api.example.com admin.example.com <관리자 화면 접속 허용 IP>
   ```
   - **관리자 키 원문은 이때 한 번만 출력됩니다.** 파일에는 해시만 저장되므로 출력된 키를 안전한 곳에 보관합니다.
   - 허용 IP를 비우면 관리자 화면은 SSH 터널로만 접속할 수 있습니다. 나중에 `.env`의 `ADMIN_ALLOW_IPS`를 바꾸고 `docker compose up -d proxy`로 적용합니다.
   - **누구나 관리자 화면에 접속하게 하려면** 허용 IP를 `0.0.0.0/0,::/0`으로 둡니다(현재 운영 설정). 접속 주소 제한만 풀리고, 로그인과 관리자 API에는 여전히 관리자 키가 필요합니다. 관리자 키는 256비트 난수라 추측으로 맞힐 수 없지만, 전체 관리자 키는 모든 서비스의 데이터를 볼 수 있으므로 다른 사람에게 나눠 주지 않습니다. 특정 서비스만 보여 줄 키는 아래 `BTS_ADMIN_API_KEYS` 설명을 따릅니다.
   - `deploy/.env`는 DB 백업과 함께 보관합니다. `BTS_PSEUDONYM_KEY`를 잃거나 바꾸면 기존 데이터의 결제 식별자·IP 토큰과 일치하지 않습니다.
2. **인증서:** 두 이름을 담은 인증서 하나를 `deploy/certs/fullchain.pem`, `deploy/certs/privkey.pem`에 둡니다. `certs/`는 커밋되지 않습니다.
   ```sh
   apt install -y certbot
   certbot certonly --standalone -d api.example.com -d admin.example.com   # 80 포트가 비어 있을 때
   mkdir -p certs && cp /etc/letsencrypt/live/api.example.com/{fullchain,privkey}.pem certs/
   ```
3. **기동:**
   ```sh
   docker compose up -d --build
   docker compose ps
   ```
   처음에는 이미지 빌드와 DB 초기화로 몇 분 걸립니다. proxy는 BTS가 준비된 뒤 기동합니다.
4. **고객사 등록:** 서비스 키를 발급하고 BTS를 다시 띄웁니다.
   ```sh
   ./service-key.sh issue demo-ticketing
   docker compose up -d bts
   ```
   출력된 서비스 ID, 키, `https://api.example.com`을 고객사에 안전하게 전달합니다. 키 원문은 다시 출력되지 않습니다.
5. **확인:**
   ```sh
   U=https://api.example.com/api/v1/users/00000000-0000-4000-8000-000000000000/credit
   curl -s -o /dev/null -w '%{http_code}\n' $U                              # 401: 키 없음
   curl -s -o /dev/null -w '%{http_code}\n' -H "X-API-Key: <서비스 키>" $U  # 404 USER_NOT_FOUND: 키 인증 통과(없는 사용자)
   ```
6. **관리자 화면:** 허용한 IP에서 `https://admin.example.com`, 또는 로컬 PC에서 `ssh -L 8088:127.0.0.1:8088 <서버>` 후 `http://localhost:8088`.
   서비스 ID에는 볼 고객사의 서비스 ID(4단계에서 발급한 값, 예: `demo-ticketing`)를, 관리자 키에는 1단계의 키를 넣습니다.
   다른 서비스 ID를 넣어도 로그인은 되지만 그 서비스의 데이터가 없으면 빈 화면입니다.
7. **인증서 자동 갱신:** 아래 "운영"의 갱신 훅을 설치합니다.

업데이트: 두 저장소를 `git pull`한 뒤 `docker compose up -d --build`. DB 구조가 바뀌었다면 아래 "기존 DB 옮기기"의 마이그레이션을 먼저 적용합니다.

## 서비스 키 관리

| 명령 | 내용 |
|---|---|
| `./service-key.sh issue <서비스ID>` | 새 키 발급. 키가 이미 1개면 교체용 두 번째 키가 되고, 이전 키도 계속 동작합니다 |
| `./service-key.sh retire <서비스ID>` | 교체 완료. 먼저 발급한 키를 지웁니다 |
| `./service-key.sh remove <서비스ID>` | 연동 종료. 그 서비스의 키를 모두 지웁니다(BTS의 데이터는 남음) |
| `./service-key.sh list` | 서비스별 키 해시 앞자리 |

바꾼 뒤에는 `docker compose up -d bts`로 적용합니다. BTS가 다시 뜨는 동안(1분 안팎) API가 응답하지 않습니다. 고객사의 이벤트 전송은 재시도로 이어지지만, 정책 결정 요청은 실패합니다(Demo는 그동안 대기열 입장을 503으로 거절). 이용자가 적은 시간에 적용합니다.

**무중단 교체:** `issue`(키 2개) → BTS 재기동 → 고객사가 새 키로 바꿈 → `retire` → BTS 재기동.

- 서비스 ID는 고객사 데이터를 구분하는 값입니다. 고객사가 보내는 `serviceId`와 같아야 하며 한 번 정하면 바꾸지 않습니다.
- 목록은 `deploy/service-keys`(해시만, 커밋하지 않음)에 저장되고 `.env`의 `BTS_API_KEY_HASHES`에 반영됩니다. `.env`의 이 값을 직접 고치지 않습니다.

## 설정과 비밀값

`deploy/.env`의 항목입니다. 모두 서버에만 두고 저장소에 커밋하지 않습니다(`.gitignore`).

| 변수 | 용도 |
|---|---|
| `API_SERVER_NAME` | 고객사가 호출하는 API 도메인 |
| `ADMIN_SERVER_NAME` | 관리자 화면 도메인 |
| `ADMIN_ALLOW_IPS` | 관리자 화면 도메인에 접속할 수 있는 IP/CIDR (쉼표 구분). 비우면 도메인으로는 아무도 접속할 수 없습니다. `0.0.0.0/0,::/0`이면 전체 공개(관리자 키는 계속 필요) |
| `HTTP_PORT`, `HTTPS_PORT` | 공개 포트 (기본 80, 443) |
| `ADMIN_PORT` | SSH 터널용 관리자 화면 포트, 127.0.0.1에만 게시 (기본 8088) |
| `AI_REPO` | ticket-fds-ai 저장소 경로 |
| `BTS_DB_PASSWORD`, `BTS_DB_ROOT_PASSWORD` | BTS MySQL |
| `BTS_ADMIN_API_KEYS` | 관리자 키 SHA-256과 조회 범위. 처음에는 전체 관리자 1개입니다. 고객사가 자기 서비스만 볼 관리자 키가 필요하면 `{"hash":"<hex>","allServices":false,"services":["<서비스ID>"]}`를 추가하고 `docker compose up -d bts`. 원문은 관리자만 보관합니다 |
| `BTS_PSEUDONYM_KEY` | 결제 식별자·IP 가명화 키(Base64 32바이트). **처음 정한 값을 바꾸지 않습니다** |
| `BTS_API_KEY_HASHES` | 고객사 서비스 키 해시. `./service-key.sh`가 관리합니다 |

compose가 고정으로 넣는 값: `AI_ENABLED=true`(BTS가 1분마다 AI 평가를 반영), `AI_BASE_URL=http://ai:8000`.

**요청 제한:** 두 단계입니다. 넘으면 모두 429 `TOO_MANY_REQUESTS` + `Retry-After`로 응답합니다.
- BTS: 서비스 키별 초당 `BTS_RATE_LIMIT_PER_SECOND`(기본 100), 순간 `BTS_RATE_LIMIT_BURST`(기본 200). `.env`에 넣어 바꾸고 `docker compose up -d bts`. `0`이면 끔
- proxy: API 주소에 접속 IP별 초당 300, 순간 600(`nginx/default.conf.template`). 키 없이 몰리는 요청을 막는 용도라 서비스 한도보다 넉넉합니다

고객사는 429를 받으면 `Retry-After`만큼 기다린 뒤 다시 보내야 합니다(Demo는 이벤트 전송에서 시도 횟수에 넣지 않고 재시도). 고객사 서버 여러 대가 같은 공인 IP로 나간다면 IP별 한도를 함께 확인합니다.

## 운영

**인증서 갱신:** Ubuntu의 certbot 패키지는 `certbot.timer`로 하루 두 번 갱신을 시도하고, 만료 30일 전부터 실제로 갱신합니다. standalone 방식은 80 포트가 필요하므로 갱신 훅으로 그동안 proxy를 멈추고, 새 인증서를 `deploy/certs/`로 복사합니다. 훅은 `/etc/letsencrypt/renewal-hooks/`에 두면 타이머가 실행하는 갱신에도 적용됩니다. root로 한 번 설치합니다.
```sh
D=/opt/CD-BTS/ticket-fds-admin/deploy   # 실제 경로
NAME=api.example.com                    # /etc/letsencrypt/live/ 아래 인증서 폴더 이름
cat > /etc/letsencrypt/renewal-hooks/pre/stop-proxy.sh <<EOF
#!/bin/sh
docker compose -f $D/compose.yaml stop proxy
EOF
cat > /etc/letsencrypt/renewal-hooks/post/copy-and-start.sh <<EOF
#!/bin/sh
cp -L /etc/letsencrypt/live/$NAME/fullchain.pem /etc/letsencrypt/live/$NAME/privkey.pem $D/certs/
chmod 600 $D/certs/privkey.pem
docker compose -f $D/compose.yaml start proxy
EOF
chmod 755 /etc/letsencrypt/renewal-hooks/pre/stop-proxy.sh /etc/letsencrypt/renewal-hooks/post/copy-and-start.sh
systemctl enable --now certbot.timer
certbot renew --dry-run    # "all simulated renewals succeeded" 확인. 시작 전에 최대 몇 분 무작위로 기다립니다
```
갱신하는 동안(1분 안팎) API와 관리자 화면이 응답하지 않습니다. 훅이 출력하는 compose 진행 메시지는 certbot이 "error output"으로 표시하지만 오류가 아닙니다.

**백업:**
```sh
docker compose exec -T bts-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction fairticket_db' > bts-$(date +%F).sql
```
`deploy/.env`와 `deploy/service-keys`도 함께 보관합니다.

## 기존 DB 옮기기

새 볼륨은 compose가 `backend/db/schema.sql`을 자동으로 적용합니다. **이미 데이터가 있는 DB**를 옮겨 올 때만 아래를 적용합니다. 적용 전에 백업합니다.

1. `backend/db/manual/`을 번호 순서대로(`038` → `040` → `056` → `062` → `063` → `067` → `081` → `083`) 한 번씩 적용합니다. 각 파일 머리말의 적용 조건을 확인합니다.
   ```sh
   docker compose exec -T bts-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot fairticket_db' < ../backend/db/manual/067-admin-query-storage.sql
   ```
2. 시각이 UTC로 저장돼 있는지 확인합니다. 이전 개발용 compose는 MySQL을 `TZ=Asia/Seoul`로 띄웠습니다(#49 PR 본문의 확인 SQL).
3. 가명화 이전 데이터는 결제 식별자·IP가 원문입니다. 한 번 변환합니다.
   ```sh
   BTS_PSEUDONYM_BACKFILL=true docker compose up -d bts
   docker compose logs -f bts | grep -m1 "Pseudonym backfill finished"   # 이벤트 수·user_card 이동 수가 출력됨
   docker compose up -d bts                                               # 기본값(false)으로 다시 기동
   ```
   변환은 반복 실행해도 결과가 같습니다. 변환 전 백업에는 원문이 남아 있으므로 백업 보관 기간을 정해 둡니다.

## 알려진 한계

- 한 서버 구성입니다. DB 이중화나 무중단 배포는 없습니다. BTS를 다시 띄우는 동안 API가 응답하지 않습니다.
- 요청 제한 한도는 전 서비스 공통이고 BTS 인스턴스 메모리에서 셉니다. 고객사 서버 IP가 정해져 있다면 방화벽에서 443을 그 IP로 제한하는 것도 권장합니다.
- CI가 없습니다. 배포 전에 각 저장소에서 테스트를 실행합니다.

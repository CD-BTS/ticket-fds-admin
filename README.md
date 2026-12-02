# 🎫 Ticket FDS Admin (`ticket-fds-admin`)

> **암표 거래 및 매크로 이상 행위 탐지 시스템 (Fraud Detection System)**
> BTS 백엔드 서버와 관리자 대시보드를 한 저장소에서 관리합니다.

## 구성

| 경로 | 내용 | 실행 안내 |
| --- | --- | --- |
| `backend/` | Spring Boot 4.1.1 / Java 17 / MySQL 8.0 백엔드 서버, DB 스키마, 부하 테스트, 스크립트 | [backend/README.md](backend/README.md) |
| `frontend/` | React + TypeScript + Vite 관리자 대시보드 | [frontend/README.md](frontend/README.md) |
| `docs/` | API 명세, ERD, 협업 컨벤션, 부하 테스트 보고서 | [docs/api-spec.md](docs/api-spec.md) |

## 빠른 실행

백엔드 (기본 `http://localhost:8080`). DB·API Key 환경변수 설정은 [backend/README.md](backend/README.md)를 따릅니다.

```powershell
cd backend
docker compose up -d mysql
.\gradlew.bat bootRun
```

프론트엔드 (기본 `http://localhost:5173`). `/api` 요청은 백엔드로 프록시됩니다.

```bash
cd frontend
npm install
cp .env.example .env      # Windows PowerShell: Copy-Item .env.example .env
npm run dev
```

## 배포 (#65)

운영 이미지는 `backend/Dockerfile`(JRE 17, 비root)과 `frontend/Dockerfile`(Vite 빌드 + nginx, `/api` → BTS)로 만듭니다.
설정과 비밀값은 모두 환경변수로 받으며 이미지에 넣지 않습니다.

Demo·AI와 함께 띄우는 통합 구성(Docker Compose, 리버스 프록시, 내부망)은
[ticket-fds-demo-ticketing `deploy/`](https://github.com/CD-BTS/ticket-fds-demo-ticketing/tree/dev/deploy)에 있습니다.
비밀값 생성, 인증서, 관리자 화면 접속(127.0.0.1 + SSH 터널), 백업 방법도 그 문서에 있습니다.

| 환경변수 | 내용 |
|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | BTS MySQL. MySQL은 UTC(`--default-time-zone=+00:00`)로 띄웁니다 |
| `BTS_API_KEY_HASHES` | 서비스 키 SHA-256 (`{"demo-ticketing":"<hex>"}`, 교체 중에는 `["<새 hex>","<이전 hex>"]`) |
| `BTS_PSEUDONYM_KEY` | 결제 식별자·IP 가명화 키(Base64 32바이트). 운영 필수. 기존 데이터는 `BTS_PSEUDONYM_BACKFILL=true`로 한 번 변환 |
| `BTS_ADMIN_API_KEYS` | 관리자 키 SHA-256 (`[{"hash":"<hex>","allServices":true,"services":[]}]`) |
| `AI_ENABLED`, `AI_BASE_URL` | AI 평가 연동. AI 서버는 내부망에만 둡니다 |

**기존 DB:** 새 DB는 `backend/db/schema.sql`만 적용하면 됩니다. 데이터가 있는 DB는 `backend/db/manual/`을 번호 순서대로
(`038` → `040` → `056` → `062` → `063` → `067`) 한 번씩 적용합니다. 각 파일 머리말의 적용 조건을 확인하고, 적용 전에 백업합니다.
이전 개발용 `backend/docker-compose.yml`은 MySQL을 `TZ=Asia/Seoul`로 띄웠으므로, 옮겨 오는 데이터의 시각이 UTC인지 확인합니다(#49 PR 본문의 확인 SQL).

## 협업 규칙

브랜치·커밋·PR 규칙은 [docs/convention.md](docs/convention.md)를 따릅니다.

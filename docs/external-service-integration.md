# 외부 서비스 연동 가이드

외부 티켓팅 서비스가 BTS(부정 예매 탐지 · 제재 모듈)를 연동할 때 필요한 내용을 정리한 문서입니다.
Demo Ticketing(ticket-fds-demo-ticketing)은 이 연동의 참조 구현이며, 다른 서비스도 같은 HTTP API만으로 연동합니다.

- 기준 코드: ticket-fds-admin `docs/#72/external-service-integration` (ca49f58), demo-ticketing `feat/#71/showcase-environment` (f572874), ticket-fds-ai `dev` (917d7e1)
- 작성 방법: 세 저장소의 코드를 읽어 확인했고, Demo Ticketing을 쓰지 않는 독립 연동 테스트를 실행해 결과를 13장에 적었습니다. 기존 테스트 전체를 다시 돌리지는 않았습니다.
- 필드별 상세 규칙은 [api-spec.md](api-spec.md), AI 평가 내부 동작은 [ai-design.md](ai-design.md), 정책 적용 기록은 [policy-application-integration.md](policy-application-integration.md)에 있습니다. 여기서는 연동에 필요한 부분만 다룹니다.

표기: **[미구현]** 은 코드에 없는 기능, **[미검증]** 은 코드는 있으나 실제 실행으로 확인한 기록이 없는 항목입니다.

---

## 1. BTS 모듈 개요

BTS는 외부 티켓팅 서비스가 보낸 행동 이벤트로 사용자별 위험도를 평가하고, 서비스가 물어볼 때 대응 정책을 돌려주는 백엔드 모듈입니다.

| BTS가 하는 일 | BTS가 하지 않는 일 |
|---|---|
| 사용자 · 공연 · 행동 이벤트 저장 | 대기열, 좌석 선점, 결제, 예매 처리 |
| 이벤트에서 AI Feature 6개 집계, AI 이상 점수 저장 | CAPTCHA 발급 · 검증 |
| 관람 이력(완료 · 노쇼) 기반 Credit 산출 | 요청 차단, 지연 등 제재의 실제 집행 |
| 정책 결정(`ALLOW` / `REQUIRE_CAPTCHA` / `DELAY` / `RESTRICT`) | 동적 QR, 기기 바인딩, 검표 |
| 실제 적용된 제재 기록 저장, 관리자 조회 API · 대시보드 | 외부 서비스로의 알림(Webhook) 전송 |

연동 방식은 REST(JSON) + `X-API-Key` 헤더 하나입니다. SDK는 없습니다. HTTP 클라이언트가 있는 언어 · 프레임워크면 연동할 수 있습니다.

---

## 2. 시스템 아키텍처 및 역할 분리

```mermaid
flowchart LR
    subgraph EXT["외부 티켓팅 서비스 (서비스별로 구현)"]
        WEB["웹/앱"] --> SRV["서비스 서버<br/>대기열 · 좌석 · 결제 · CAPTCHA · 검표"]
        SRV --> OBX[("전송 대기 저장소<br/>(Outbox 권장)")]
    end
    subgraph BTS["BTS"]
        API["BTS API (ticket-fds-admin)<br/>X-API-Key 인증"]
        DB[("MySQL<br/>service_id로 논리 분리")]
        SCH["AI 평가 스케줄러<br/>기본 60초 주기"]
        AI["ticket-fds-ai<br/>POST /predict/batch"]
        ADM["관리자 대시보드"]
        API --> DB
        SCH --> DB
        SCH -- "Feature 6개" --> AI
        AI -- "anomalyScore" --> SCH
        ADM -- "관리자 키" --> API
    end
    SRV -- "① 사용자 · 공연 등록" --> API
    OBX -- "② 행동 이벤트 (비동기)" --> API
    SRV -- "③ 정책 결정 요청 (동기)" --> API
    OBX -- "④ 정책 적용 결과 (비동기)" --> API
```

| 구분 | 담당 | 내용 |
|---|---|---|
| 원시 이벤트 전송 | 외부 서비스 | 예매 시도 · 예매 · 취소 · 검표 이벤트를 발생 시각과 함께 전송 |
| Feature 계산 | BTS | 저장된 이벤트에서 직접 집계. 외부 서비스는 Feature를 계산하지 않습니다 |
| AI 평가 · Credit 산출 | BTS | 스케줄러가 주기적으로 수행. 외부에서 호출할 API 없음 |
| 정책 **결정** | BTS | Credit과 최신 이상 점수로 조치를 정해 응답 |
| 정책 **적용** | 외부 서비스 | CAPTCHA 요구, 후순위 배치, 차단을 직접 구현 |
| 적용 결과 보고 | 외부 서비스 | 실제로 적용한 시점에 BTS로 전송 |
| 브라우저 호출 | 없음 | BTS에 CORS 설정이 없고 서비스 키는 서버에만 둡니다. 브라우저가 BTS를 직접 호출하지 않습니다 |

ticket-fds-ai는 BTS 내부에서만 호출합니다. 인증이 없고 서비스 ID 개념도 없으므로 외부에 노출하지 않습니다.

---

## 3. 서비스 등록 및 인증

### 3.1 서비스 등록 방식

서비스 목록을 담는 DB 테이블이나 등록 API는 없습니다. BTS 서버의 환경변수에 서비스 ID와 **API Key의 SHA-256 해시**를 넣고 재시작하면 등록됩니다(`ApiKeyConfiguration`, `ApiKeyAuthenticator`).

```text
BTS_API_KEY_HASHES={"demo-ticketing":"<64자리 해시>","ticket-service-b":["<새 키 해시>","<이전 키 해시>"]}
```

| 규칙 | 내용 |
|---|---|
| 서비스 ID | 1~50자, 앞뒤 공백 불가, 대소문자 구분 |
| 키 | 서비스당 1~2개(교체용, 배열로 지정). 같은 키 해시가 두 번 나오면 기동 실패 |
| 키 원문 | BTS에 저장하지 않음. 해시만 설정에 둠 |
| 미설정 · `{}` | 모든 서비스 API 요청이 401 |
| 변경 반영 | 환경변수 수정 후 **BTS 재시작** 필요 |

신규 서비스 추가 절차:

1. BTS 운영자가 충분히 긴 난수 키를 만들고 SHA-256 해시를 계산합니다.
2. `BTS_API_KEY_HASHES`에 `"<서비스 ID>":"<해시>"`를 추가하고 BTS를 재시작합니다.
3. 대시보드를 쓸 관리자 키의 범위에 새 서비스 ID를 넣습니다(3.3).
4. 키 원문을 안전한 경로로 외부 서비스에 전달합니다.

DB 스키마 변경, 코드 수정, 서비스별 테이블 생성은 필요 없습니다.

운영 배포 구성([deploy/](../deploy/README.md))에서는 1·2단계와 키 교체를 `deploy/service-key.sh`(`issue`, `retire`, `remove`)가 대신합니다. 관리자 키 범위는 `deploy/.env`의 `BTS_ADMIN_API_KEYS`에서 바꿉니다.

키 교체: 새 키 해시를 `["<새 해시>","<이전 해시>"]`로 추가하고 재시작 → 외부 서비스가 새 키로 바꿈 → 이전 해시를 지우고 재시작. 두 키가 함께 통하는 동안 요청이 끊기지 않습니다.

```powershell
# 키 해시 계산 예 (키 원문은 화면 · 로그 · Git에 남기지 않습니다)
$bytes = [Text.Encoding]::UTF8.GetBytes($env:NEW_SERVICE_KEY)
-join ([Security.Cryptography.SHA256]::Create().ComputeHash($bytes) | ForEach-Object { $_.ToString('x2') })
```

### 3.2 서비스 키 인증

보호 경로(`ApiKeyFilter`): `/api/v1/users/**`, `/api/v1/events/**`, `/api/v1/concerts/**`, `/api/v1/policy-applications`, `/api/v1/admin/**`

| 상황 | 응답 |
|---|---|
| `X-API-Key` 없음, 빈 값, 틀린 키, 헤더가 2개 이상 | 401 `UNAUTHORIZED` |
| 서비스 키로 `/api/v1/admin/**` 호출 | 403 `FORBIDDEN` |
| 서비스 키별 요청 제한 초과 (기본 초당 100개, 순간 200개) | 429 `TOO_MANY_REQUESTS` + `Retry-After`(초). 요청은 처리되지 않음 |
| 관리자 키로 서비스 API 호출 | 403 `FORBIDDEN` |
| 본문 `serviceId`가 키의 서비스와 다름 | 403 `FORBIDDEN` |

서비스 ID는 키에서 결정됩니다. 본문에 `serviceId`가 있는 API(사용자 등록, 이벤트, 정책 적용)는 그 값이 키의 서비스와 같은지만 확인합니다. 다른 서비스 ID를 적어 그 서비스의 데이터를 쓰거나 읽을 수 없습니다.

### 3.3 관리자 키 인증

```text
BTS_ADMIN_API_KEYS=[{"hash":"<해시>","allServices":false,"services":["ticket-service-b"]},
                    {"hash":"<다른 해시>","allServices":true,"services":[]}]
```

- 범위 관리자: `allServices=false` + 비어 있지 않은 `services`. 그 서비스만 조회합니다.
- 전체 관리자: `allServices=true` + 빈 `services`.
- 서비스 키와 같은 해시, 관리자 키끼리 같은 해시는 기동 실패입니다.
- 범위 밖 `serviceId` 지정은 403, 범위 밖 사용자 조회는 404 `USER_NOT_FOUND`입니다.

### 3.4 서비스 간 데이터 격리

모든 서비스가 같은 DB를 쓰고 `service_id` 컬럼으로 구분합니다(논리적 격리). 물리적 분리는 없습니다.

| 대상 | 격리 방식 | 다른 서비스가 접근하면 |
|---|---|---|
| 사용자 | `UNIQUE (service_id, external_user_id)`. BTS가 내부 UUID 발급 | 조회 404 `USER_NOT_FOUND` |
| 이벤트 | 사용자가 같은 서비스 소속인지 확인. 멱등 키 `(service_id, external_event_id)` | 등록 404 `USER_NOT_FOUND` |
| 공연 | `UNIQUE (service_id, concert_id)`. 서비스 ID는 키에서 결정 | 다른 서비스 행을 건드릴 수 없음 |
| 티켓 이력 | `UNIQUE (service_id, ticket_id)` | 조회 404 |
| Credit 조회 · 재평가 | 사용자 소속 확인 | 404 `USER_NOT_FOUND` |
| 정책 결정 | 사용자 소속 확인 | 404 `USER_NOT_FOUND` (이전에는 403) |
| 정책 적용 기록 | 사용자 · 결정이 같은 서비스인지 확인. 멱등 키 `(service_id, external_application_id)` | 사용자 404, 결정 404 `RESOURCE_NOT_FOUND` |
| 카드 공유 · IP 밀집도 Feature | 같은 `service_id`의 BOOKING 이벤트만 집계 | 다른 서비스의 같은 결제 식별자 · IP는 합산되지 않음 |
| 카드 공유 룰 감점 | 해시 입력에 serviceId 포함 | 다른 서비스와 같은 식별자여도 다른 해시 |
| 관리자 조회 | 관리자 키의 서비스 범위 | 403 또는 404 |

**같은 `externalUserId`를 여러 서비스가 쓰는 경우**: 서비스마다 다른 BTS 사용자(UUID)가 만들어지고 이벤트, 이상 점수, Credit, 정책이 각각 따로 관리됩니다. 서비스 A의 제재가 서비스 B의 같은 ID 사용자에게 영향을 주지 않습니다. 반대로 서비스 간 위험 정보 공유 기능도 없습니다.

격리되지 않고 공유되는 것:

- **AI 모델과 정책 임계값**: 모든 서비스가 같은 모델(`fds-if-v4.0.0`)과 같은 기준을 씁니다. 서비스별 설정은 없습니다.
- **AI 평가 스케줄러**: 한 주기에 전체 서비스 합쳐 최대 500명(`AI_MAX_USERS_PER_RUN`)을 오래 기다린 순으로 평가합니다. 한 서비스의 이벤트가 몰리면 다른 서비스의 평가가 늦어질 수 있습니다.
- **DB 자원**: 서비스 키별 요청 제한(3.2)으로 한 서비스가 처리량을 독차지하지 못하게 합니다. 한도는 모든 서비스에 같은 값이 적용됩니다.

---

## 4. 외부 서비스 연동 절차

### 4.1 API 목록

모든 요청은 `X-API-Key: <서비스 키>`가 필요하고, 본문이 있으면 `Content-Type: application/json`입니다.
응답은 공통 형식 `{"success": bool, "code": string, "data": object|null, "message": string}`입니다.

| 용도 | Method · Endpoint | 필수 | 선택 | 성공 응답 |
|---|---|---|---|---|
| 사용자 등록 | `POST /api/v1/users` | `serviceId`, `externalUserId`(≤100) | `accountStatus`(`ACTIVE`\|`SUSPENDED`, 기본 `ACTIVE`) | 신규 201, 기존 200. `data.userId`(UUID) |
| 사용자 조회 | `GET /api/v1/users/{userId}` | — | — | 200. Credit, `anomalyScore`, `latestAction` 포함 |
| 공연 등록 · 갱신 | `PUT /api/v1/concerts/{concertId}` | `name`, `startsAt`, `endsAt`, `venue` | — | 항상 200 (upsert) |
| 이벤트 전송 | `POST /api/v1/events` | `serviceId`, `externalEventId`(≤100), `userId`, `eventType`, `occurredAt` + 유형별 필드(5장) | `metadata` | 신규 201, 재전송 200 |
| 정책 결정 | `POST /api/v1/users/{userId}/policy-decisions` | `context`(`QUEUE_JOIN`\|`BOOKING_ATTEMPT`) | `concertId`(≤50) | 201. `data.action`, `data.decisionId` |
| 정책 적용 결과 | `POST /api/v1/policy-applications` | 8장 참고 | — | 신규 201, 재전송 200 |
| Credit 조회 | `GET /api/v1/users/{userId}/credit`, `/credit-history` | — | — | 200 |
| 이벤트 · 예매 이력 조회 | `GET /api/v1/users/{userId}/events`, `/bookings` | — | `page`, `size`, `sort`, 필터 | 200 (페이지) |
| 예매 시도 조회 | `GET /api/v1/events/booking-attempts` | — | `concertId`, `userId`, `page`, `size` | 200 |
| 사용자 목록 | `GET /api/v1/users` | — | `page`, `size`, `sort` | 200 (자기 서비스만) |
| Credit 수동 재평가 | `POST /api/v1/users/{userId}/credit/evaluate` | — | `triggerReason`, `recentIpAttemptCount`, `intervalVariance` | 200 |

- `userId`는 BTS가 발급한 UUID입니다. 외부 서비스는 `externalUserId → userId` 매핑을 **자기 DB에 저장**해야 합니다. 이벤트와 정책 API는 `externalUserId`를 받지 않습니다.
- Credit 수동 재평가는 일반 연동에 필요하지 않습니다. AI 평가와 관람 이력 변경 시 BTS가 자동으로 Credit을 갱신합니다.
- 사용자 삭제, 상태 변경, 공연 삭제 API는 없습니다 **[미구현]**.

### 4.2 호출 순서

```mermaid
sequenceDiagram
    autonumber
    participant U as 사용자
    participant S as 외부 서비스 서버
    participant B as BTS API
    participant A as AI 스케줄러 / ticket-fds-ai

    Note over S,B: 사전 준비
    S->>B: PUT /concerts/{concertId} (공연 등록, 주기적으로 재전송)
    S->>B: POST /users (최초 1회)
    B-->>S: userId(UUID) → 서비스 DB에 저장

    Note over U,B: 대기열 입장
    U->>S: 대기열 입장 요청
    S->>B: POST /users/{userId}/policy-decisions {context: QUEUE_JOIN, concertId}
    B-->>S: action, decisionId
    S->>S: action에 따라 허용 · CAPTCHA · 후순위 · 차단
    S-->>B: POST /policy-applications (실제 적용한 경우만, 비동기)
    S-->>B: POST /events BOOKING_ATTEMPT (단계마다, 비동기)

    Note over U,B: 좌석 선점 · 결제
    U->>S: 좌석 선점
    S->>B: POST /users/{userId}/policy-decisions {context: BOOKING_ATTEMPT, concertId}
    B-->>S: action (RESTRICT면 선점 거부)
    U->>S: 결제 완료
    S-->>B: POST /events BOOKING (비동기)

    Note over B,A: BTS 내부 (기본 60초 주기)
    A->>B: 새 이벤트가 있는 사용자의 Feature 6개 집계
    A->>A: POST /predict/batch
    A->>B: anomalyScore 저장 → Credit 재산출

    Note over U,B: 이후
    U->>S: 취소 / 공연장 입장
    S-->>B: POST /events CANCEL / CHECK_IN (비동기)
    B->>B: 관람 이력 갱신 → Credit 재산출, 공연 종료 후 미입장은 NO_SHOW
```

### 4.3 외부 서비스 개발자가 할 일

1. BTS 운영자에게 서비스 ID와 서비스 키, (대시보드용) 관리자 키를 받습니다.
2. 서버 설정에 BTS 주소, 서비스 ID, 서비스 키를 둡니다. 키를 브라우저 · 앱 · Git · 로그에 내보내지 않습니다.
3. 회원 테이블에 BTS `userId`(UUID) 컬럼을 추가하고, 첫 연동 시점에 `POST /users`로 받아 저장합니다.
4. 공연 생성 · 변경 시 `PUT /concerts/{concertId}`를 호출합니다. 주기적 재전송도 안전합니다(upsert).
5. 예매 흐름의 각 지점에서 이벤트를 만들어 전송 대기 저장소에 넣고, 워커가 `POST /events`로 보냅니다(5장, 10장).
6. 대기열 입장과 좌석 선점 직전에 정책 결정을 요청하고, 조치를 직접 적용합니다(7장).
7. 제재를 실제로 적용한 시점에 적용 결과를 보냅니다(8장).
8. 자기 서비스 ID와 키로 13장의 독립 연동 테스트와 같은 순서를 격리 환경에서 확인합니다.

---

## 5. 이벤트 및 Metadata 명세

### 5.1 공통 규칙

| 항목 | 규칙 |
|---|---|
| `externalEventId` | 서비스 안에서 고유한 멱등 키. 이벤트를 만들 때 한 번 정하고 재시도 때 바꾸지 않습니다 |
| `occurredAt` | **실제 발생 시각**. ISO 8601 + UTC 오프셋 필수(`Z`, `+09:00`), 밀리초까지. 오프셋이 없거나 마이크로초가 0이 아니면 400 |
| `metadata` | JSON 객체. 정해진 키 외의 추가 키도 그대로 저장되고 조회 API와 관리자 화면에 그대로 나옵니다 |
| 필드 이름 | 최상위와 metadata 모두 camelCase. snake_case 별칭 없음 |
| 전송 단위 | 요청 1건에 이벤트 1건. 배치 API 없음 **[미구현]** |
| 수정 · 삭제 | 불가. 같은 `externalEventId`로 다른 내용을 보내면 409 |

`occurredAt`에 서버 수신 시각을 쓰지 마세요. 예매 간격 Feature가 이 값으로 계산됩니다. 재시도로 늦게 도착해도 원래 발생 시각을 그대로 보내야 합니다.

### 5.2 이벤트 유형

| eventType | 보내는 시점 | 최상위 필수 | metadata |
|---|---|---|---|
| `BOOKING_ATTEMPT` | 예매 시도의 각 단계 전환 | — | 아래 5.3 (필수 8개) |
| `BOOKING` | 결제 · 예매 확정 | `bookingId` | `ticketIds`, `concertId`, `performanceStartsAt`, `performanceEndsAt`, `paymentIdentifier`, `ipAddress` |
| `CANCEL` | 예매 취소 | `bookingId` | `ticketIds`(없으면 그 예매의 모든 티켓), `concertId` |
| `CHECK_IN` | 검표 성공(티켓 1장당 1건) | `ticketId` | `concertId`, `performanceStartsAt`, `performanceEndsAt`. 최상위 `bookingId` 권장 |

BOOKING · CANCEL · CHECK_IN의 metadata는 형식상 모두 선택입니다. 빠뜨려도 이벤트는 저장됩니다. 다만 아래 기능이 동작하지 않습니다.

| metadata 키 | 유형 | 없을 때 |
|---|---|---|
| `ticketIds` (문자열 배열, 각 ≤100자) | BOOKING | 관람 이력이 만들어지지 않아 노쇼 판정과 Credit 반영이 안 됨 |
| `performanceStartsAt`, `performanceEndsAt` (오프셋 포함 ISO 8601) | BOOKING, CHECK_IN | `concertId`로 등록된 공연 정보를 대신 사용. 그것도 없으면 관람 이력 미생성. 종료 시각이 없으면 노쇼 판정 안 함 |
| `concertId` (≤50자) | 전체 | 공연별 관리자 통계에서 빠짐. `PUT /concerts`의 ID와 대소문자까지 같아야 함 |
| `paymentIdentifier` (문자열) | BOOKING | `cardReuseCount`가 1로 고정, 카드 공유 룰 감점 없음 |
| `ipAddress` (문자열) | BOOKING | `ipBookingDensity`가 1로 고정 |
| `ipAddress` (문자열) | BOOKING_ATTEMPT | IP 집중도 룰 감점 없음 |
| `bookingDurationSeconds` (0 이상 숫자), `deviceChanged` (boolean) | 전체 | 형식만 검증하고 저장합니다. **현재 Feature · Credit 계산에 쓰이지 않습니다** |

### 5.3 BOOKING_ATTEMPT metadata (필수, 하나라도 틀리면 400)

| 키 | 규칙 |
|---|---|
| `attemptId` | 소문자 표준 형식 UUID 문자열. 한 번의 예매 시도 전체에 같은 값 |
| `transitionId` | 비어 있지 않은 문자열, ≤100자 |
| `concertId` | 비어 있지 않은 문자열, ≤50자 |
| `stage` | `STARTED`, `CAPTCHA`, `QUEUE`, `SEAT_SELECTION`, `SEAT_HOLD`, `PAYMENT`, `COMPLETED` |
| `status` | `ENTERED`, `SUCCEEDED`, `REJECTED`, `FAILED`, `ABANDONED`, `EXPIRED` |
| `sequence` | 1 이상의 정수. 한 시도 안에서 증가 |
| `source` | `SERVER` 또는 `CLIENT_REPORT` |
| `recordedAt` | 오프셋 포함 ISO 8601 |

추가 규칙:

- `STARTED` + `ENTERED`는 `sequence`가 1이어야 합니다. `STARTED`의 status는 `ENTERED` 또는 `ABANDONED`만 됩니다.
- `COMPLETED`는 status가 `SUCCEEDED`여야 하고 metadata에 `bookingId`(문자열)가 있어야 합니다.
- 최상위 `bookingId`, `ticketId`는 필요 없습니다.
- 단계 이벤트는 도착 순서가 바뀌어도 됩니다. BTS는 `sequence`가 가장 큰 이벤트를 마지막 상태로 봅니다.
- 관리자 통계의 "예매 시도 수"는 `STARTED/ENTERED`가 있는 시도만 셉니다. 시작 이벤트를 빠뜨리면 통계에서 빠집니다.

**모든 단계를 다 보낼 필요는 없습니다.** AI Feature는 `attemptId`별 가장 이른 이벤트의 시각만 씁니다. 최소 구성은 시도마다 `STARTED/ENTERED` 1건입니다. 단계별 이벤트는 관리자 화면의 성공 · 실패 · 진행 통계에 쓰입니다.

### 5.4 관람 이력과 노쇼

| 이벤트 | 티켓 상태 변화 |
|---|---|
| BOOKING | 티켓마다 `BOOKED` 생성 |
| CANCEL | `BOOKED` → `CANCELLED`, 늦게 도착했으면 `NO_SHOW` → `CANCELLED` |
| CHECK_IN | `BOOKED` → `COMPLETED`, 늦게 도착했으면 `NO_SHOW` → `COMPLETED` |
| (BTS 주기 작업) | 공연 종료 + 유예 1시간(`NO_SHOW_GRACE`)이 지난 `BOOKED` → `NO_SHOW` |

CHECK_IN이 BOOKING보다 먼저 도착해도, CANCEL이 BOOKING보다 먼저 도착해도(`ticketIds`가 있을 때) 처리됩니다. 그래도 같은 예매의 이벤트는 발생 순서대로 보내는 것을 권장합니다.

검표 이벤트를 보내지 않으면 모든 티켓이 공연 종료 후 `NO_SHOW`가 되어 Credit이 떨어집니다. **BOOKING에 `ticketIds`를 넣는다면 CHECK_IN도 반드시 연동해야 합니다.**

---

## 6. AI Feature 산출 및 데이터 요구사항

### 6.1 누가 계산하는가

**외부 서비스는 원시 이벤트만 보냅니다. Feature는 BTS가 계산합니다**(`FeatureAggregationService`).
ticket-fds-ai는 BTS가 계산한 숫자 6개만 받습니다. 결제 식별자와 IP 원문은 AI 서버로 가지 않습니다.

### 6.2 Feature 6개

집계 구간은 모두 **분석 시각 기준 최근 30일**(`분석 시각 − 30일 ≤ occurredAt ≤ 분석 시각`)이고, 한 사용자의 이벤트만 봅니다. 분석 시각은 스케줄러가 도는 시각(UTC, 초 단위)입니다.

| Feature | 정의 | 쓰는 이벤트 · 필드 | 최소 데이터 | 값이 없을 때 |
|---|---|---|---|---|
| `bookingCount` | 고유 예매 시도 수 | `BOOKING_ATTEMPT`의 `metadata.attemptId` | — | 0이면 AI가 `INSUFFICIENT_DATA`로 판정 보류 |
| `avgBookingInterval` | 시도 시작 시각을 정렬했을 때 인접 간격의 평균(초) | `BOOKING_ATTEMPT`의 `attemptId`, `occurredAt` | 시도 2건 | null 전송 → AI가 학습 데이터 중앙값으로 대체 |
| `bookingIntervalVariance` | 같은 간격의 모분산(초²) | 위와 같음 | 간격 5개(시도 6건) | null 전송 → 중앙값 대체 |
| `cancelRate` | 취소된 예매 수 ÷ 예매 수 | `BOOKING`, `CANCEL`의 `bookingId` | 예매 1건 | null 전송 → 중앙값 대체 |
| `cardReuseCount` | 사용자가 쓴 결제 식별자별로, 같은 서비스에서 그 식별자로 예매한 고유 계정 수의 최댓값(본인 포함) | `BOOKING`의 `metadata.paymentIdentifier` | — | 1 |
| `ipBookingDensity` | 같은 방식으로 IP별 고유 계정 수의 최댓값(본인 포함) | `BOOKING`의 `metadata.ipAddress` | — | 1 |

- 시도 시작 시각은 그 `attemptId`의 구간 내 가장 이른 이벤트의 `occurredAt`입니다.
- 같은 `bookingId`의 BOOKING이 여러 건이면 처음 1건만 셉니다.
- 계산할 수 없는 값은 0이 아니라 null로 보냅니다. BTS가 처리하므로 외부 서비스가 신경 쓸 부분은 아닙니다.

### 6.3 연동 수준별 결과

| 보내는 이벤트 | 결과 |
|---|---|
| BOOKING · CANCEL · CHECK_IN만 | `bookingCount`가 0이라 **AI 평가가 한 번도 되지 않습니다**. 정책은 Credit만으로 결정됩니다 |
| + BOOKING_ATTEMPT (시도마다 1건 이상) | AI 평가 시작. 시도 6건 미만이면 분산은 중앙값 대체라 신뢰도가 낮습니다 |
| + BOOKING에 `paymentIdentifier`, `ipAddress` | 카드 공유 · IP 밀집도 반영. 현재 모델의 탐지는 이 두 신호에 많이 의존합니다(ai 저장소 `REPORT_FINAL_MODEL.md`) |
| + BOOKING_ATTEMPT에 `ipAddress` | IP 집중도 룰 감점(최근 10분 같은 IP 시도 5건 이상) 동작 |

### 6.4 AI 평가 시점과 결과

- BTS에 `AI_ENABLED=true`가 설정돼 있어야 합니다. **기본값은 false**이고, 그때는 평가가 돌지 않습니다.
- 기본 60초 주기(`AI_POLL_MS`)로, 새 이벤트가 들어온 사용자만 다시 평가합니다. 이벤트 전송 직후의 정책 결정에는 아직 반영되지 않을 수 있습니다.
- 결과 `anomalyScore`는 0~1이고 **0.5 이상이 이상 판정**입니다. 매크로일 확률이 아닙니다.
- `INSUFFICIENT_DATA`와 `INVALID`는 점수를 만들지 않고, 기존 점수를 덮어쓰지도 않습니다.
- 평가에 유효 기간이 없습니다. 이후 이벤트가 없으면 마지막 점수가 계속 쓰입니다.
- 현재 모델은 **합성 데이터로만 학습**했습니다. 실제 서비스 트래픽에서의 정확도는 확인되지 않았습니다 **[미검증]**.

### 6.5 결제 식별자와 IP

BTS는 두 값을 **문자열 일치 여부로만** 비교합니다. 형식을 해석하지 않습니다.

| 항목 | 요구사항 |
|---|---|
| 결제 식별자 | 같은 결제수단이면 계정이 달라도 **항상 같은 문자열**이어야 합니다. 앞뒤 공백 없이 보냅니다 |
| IP | BOOKING과 BOOKING_ATTEMPT에서 같은 표기여야 합니다. 프록시 뒤라면 신뢰하는 프록시의 `X-Forwarded-For`에서 실제 클라이언트 IP를 뽑아야 합니다. 그러지 않으면 모든 계정이 같은 IP로 집계되어 오탐이 납니다 |

개인정보 주의:

- **카드번호, 계좌번호 원문을 보내지 마세요.** PG사의 빌링키 · 카드 지문 등을 서비스 비밀키로 HMAC한 값처럼 되돌릴 수 없는 가명 식별자를 권장합니다. 전송 구간과 외부 서비스 쪽 로그에는 보낸 값이 그대로 남기 때문입니다.
- BTS는 `BTS_PSEUDONYM_KEY`가 설정되어 있으면 결제 식별자와 IP를 **저장 전에 `ps1:` 토큰(서버 비밀키 HMAC)으로 바꿉니다.** DB, 이벤트 조회 API, 관리자 대시보드에는 토큰만 남습니다. 일치 비교만 하므로 Feature와 룰 감점은 원문일 때와 같습니다. 키가 없으면 받은 그대로 저장합니다(개발 기본값). 운영 배포 구성([deploy/](../deploy/README.md))은 키를 필수로 둡니다.
- 외부 서비스가 이미 가명화한 값을 보내도 BTS가 한 번 더 토큰으로 바꿉니다. 같은 값은 같은 토큰이므로 결과는 같습니다.
- 이벤트 삭제 · 수정 API가 없습니다. 개인정보 삭제 요청 대응 수단이 BTS에 없습니다 **[미구현]**.
- 서비스 간에는 같은 식별자를 보내도 합산되지 않습니다.

---

## 7. Credit 및 제재 정책 연동

### 7.1 Credit

```
BaseCredit     = 100 × (A + 5) / (A + 2N + 1.5C + 10)      A 관람 완료, N 노쇼, C 자동 취소 (티켓 수)
AI 감점        = 40 × max(0, 2 × anomalyScore − 1)          점수 0.5 이하 0점, 1.0이면 40점
Rule 감점      = min(30, 카드 공유 + IP 집중 + 간격 분산)     각각 5~15점
Credit         = round(clamp(BaseCredit − min(70, AI 감점 + Rule 감점), 0, 100))
```

- 신규 사용자는 50점입니다. 등급은 40 이상 `NORMAL`, 20~39 `SUSPICIOUS`, 19 이하 `HIGH_RISK`.
- AI 평가가 저장될 때와 관람 이력이 바뀔 때 BTS가 자동으로 다시 계산합니다.
- `C`(자동 취소)를 만드는 이벤트 경로가 없습니다. 현재 API로는 항상 0입니다 **[미구현]**.

### 7.2 정책 결정 요청

```http
POST /api/v1/users/{userId}/policy-decisions
X-API-Key: <서비스 키>
Content-Type: application/json

{"context": "QUEUE_JOIN", "concertId": "c1"}
```

```json
{"success": true, "code": "COMMON_201", "message": "대응 정책이 결정되었습니다.",
 "data": {"decisionId": 123, "userId": "<UUID>", "context": "QUEUE_JOIN", "creditScore": 31,
          "anomalyScore": 0.68, "action": "REQUIRE_CAPTCHA", "reason": "의심 사용자 판정: ...",
          "decidedAt": "2026-11-24T05:01:00Z", "concertId": "c1"}}
```

| 오류 | 응답 |
|---|---|
| `context`가 두 값 외 | 400 `INVALID_CONTEXT` |
| 없는 사용자, 다른 서비스의 사용자 | 404 `USER_NOT_FOUND` |

판정 기준(위에서부터 먼저 맞는 것, `PolicyDecisionService`):

| 조건 | action |
|---|---|
| AI 평가 없음 | Credit ≥ 40 `ALLOW` / 20~39 `REQUIRE_CAPTCHA` / < 20 `DELAY` |
| Credit < 20 그리고 anomalyScore ≥ 0.85 | `RESTRICT` |
| Credit < 20 또는 anomalyScore ≥ 0.70 | `DELAY` |
| Credit < 40 또는 anomalyScore ≥ 0.50 | `REQUIRE_CAPTCHA` |
| 그 외 | `ALLOW` |

- 호출할 때마다 `policy_decision` 행이 새로 생기고 새 `decisionId`가 나옵니다. 멱등 키가 없으므로 재시도하면 결정이 하나 더 생깁니다(부작용은 통계상 결정 건수 증가뿐).
- BTS는 결정을 캐시하지 않고 유효 기간도 정하지 않습니다. 제재를 적용할 지점마다 새로 묻는 것을 권장합니다.
- 조회 시점: **대기열 입장 직전**(`QUEUE_JOIN`)과 **좌석 선점 직전**(`BOOKING_ATTEMPT`). `context`는 기록용이며 판정 기준은 같습니다.
- `GET /users/{userId}`의 `latestAction`은 과거 결정 조회용입니다. 정책 결정 대신 쓰지 마세요.
- 기준값은 코드에 고정돼 있습니다. 서비스별로 바꿀 수 없습니다 **[미구현]**.

### 7.3 조치별 적용 방법

BTS는 조치 이름만 돌려줍니다. 지연 시간, CAPTCHA 종류 같은 세부값은 없습니다. 아래는 Demo Ticketing의 구현이며 권장 해석입니다.

| action | 의미 | 외부 서비스가 구현할 것 (Demo 기준) | 적용 결과 보고 |
|---|---|---|---|
| `ALLOW` | 정상 | 그대로 진행 | 보내지 않음 (보내면 400) |
| `REQUIRE_CAPTCHA` | 추가 인증 | CAPTCHA를 통과해야 대기열 입장. 통과 증표는 사용자 · 1회용으로 묶음 | `CHALLENGED` → `PASSED` 또는 `FAILED` |
| `DELAY` | 후순위 | CAPTCHA 요구 + 일반 대기열이 빈 뒤에만 입장시키는 별도 후순위 대기열 | `DELAYED` (CAPTCHA는 따로 보고하지 않음) |
| `RESTRICT` | 차단 | 대기열 입장과 좌석 선점 거부 | `BLOCKED` |

대기열이 없는 서비스라면 `DELAY`를 일정 시간 대기나 요청 속도 제한으로 구현할 수 있습니다. 어떤 방식이든 "실제로 지연시켰을 때" `DELAYED`를 보내면 됩니다.

---

## 8. 실제 정책 적용 결과 전송

정책 응답을 받았다는 사실이 아니라, **제재를 실제로 적용한 순간**에만 보냅니다.

```http
POST /api/v1/policy-applications
X-API-Key: <서비스 키>
Content-Type: application/json

{"serviceId": "ticket-service-b", "externalApplicationId": "pa-123-CHALLENGED",
 "userId": "<UUID>", "decisionId": 123, "concertId": "c1",
 "action": "REQUIRE_CAPTCHA", "result": "CHALLENGED", "appliedAt": "2026-11-24T05:01:02.123Z"}
```

| 필드 | 규칙 |
|---|---|
| `externalApplicationId` | 멱등 키(≤100자). `pa-{decisionId}-{result}`처럼 내용과 1:1인 값 권장 |
| `decisionId` | 그 제재의 근거가 된 정책 결정. 같은 사용자 · 같은 서비스의 결정이어야 함 |
| `concertId` | 필수. 결정에 공연 ID가 있으면 같아야 함(다르면 409) |
| `action` | 결정의 action과 같아야 함(다르면 409) |
| `result` | `REQUIRE_CAPTCHA`: `CHALLENGED`\|`PASSED`\|`FAILED`, `DELAY`: `DELAYED`, `RESTRICT`: `BLOCKED`. 그 외 400 |
| `appliedAt` | 오프셋 포함 ISO 8601, 밀리초까지 |

- 응답: 신규 201, 같은 키 · 같은 내용 재전송 200, 같은 키 · 다른 내용 409.
- 적용 결과는 `behavior_event`와 분리 저장됩니다. AI Feature와 Credit에 영향을 주지 않습니다. **Event API로 보내지 마세요.**
- 보내지 않아도 탐지와 정책 결정은 동작합니다. 관리자 화면의 실제 제재 통계만 "기록 없음"(`sanctions.recorded = false`)으로 나옵니다.
- 정책 결정에 `concertId`를 넣어 요청해야 공연별 제재 통계가 정확합니다.

---

## 9. 관리자 대시보드 이용

- 대시보드(ticket-fds-admin `frontend`) 로그인 화면에 **서비스 ID**와 **관리자 API Key**를 입력합니다. 키는 브라우저 메모리에만 두며 새로고침하면 다시 입력합니다.
- 관리자 키의 범위에 해당 서비스 ID가 들어 있어야 합니다(3.3). 서비스 키로는 로그인할 수 없습니다(403).
- 대시보드는 `/api` 요청을 BTS로 프록시합니다. BTS에 CORS 설정이 없으므로 같은 출처로 배포하거나 프록시를 둬야 합니다.

| 조회 | Endpoint (관리자 키) |
|---|---|
| 요약 통계 | `GET /api/v1/admin/summary?serviceId=` |
| 사용자 목록 · 상세 | `GET /api/v1/admin/users`, `/admin/users/{userId}` |
| 사용자 이력 | `/admin/users/{userId}/events`, `/bookings`, `/assessments`, `/assessment-attempts`, `/credit-history`, `/features` |
| 공연 목록 · 상세 · 추이 · 참여자 | `GET /api/v1/admin/concerts?serviceId=`, `/{concertId}`, `/{concertId}/trends`, `/{concertId}/users` |

공연 관련 조회는 `serviceId`가 필수입니다. 모두 읽기 전용이며 평가나 정책을 만들지 않습니다. 파라미터와 응답은 [api-spec.md](api-spec.md)를 참고하세요.

화면에 데이터가 나오려면: 공연 등록(`PUT /concerts`), 이벤트의 `metadata.concertId`, `STARTED/ENTERED` 시도 이벤트, (제재 통계는) 정책 적용 결과 전송이 필요합니다.

---

## 10. 장애 대응 및 멱등성

### 10.1 멱등 키

| API | 멱등 키 | 같은 내용 재전송 | 다른 내용 |
|---|---|---|---|
| `POST /users` | `(serviceId, externalUserId)` | 200, 기존 사용자 반환(상태 · Credit 불변) | — (`accountStatus`가 달라도 기존 유지) |
| `PUT /concerts/{id}` | `(serviceId, concertId)` | 200 | 200, 갱신 |
| `POST /events` | `(serviceId, externalEventId)` | 200, 기존 이벤트 반환. 이력 · Credit 재처리 없음 | 409 `DATA_CONFLICT` |
| `POST /policy-applications` | `(serviceId, externalApplicationId)` | 200 | 409 `DATA_CONFLICT` |
| `POST /policy-decisions` | **없음** | 매번 새 결정 | — |

이벤트 비교는 JSON 키 순서를 무시하고 숫자는 값으로 비교합니다(`1` = `1.0`). `occurredAt`은 같은 순간이면 오프셋 표기가 달라도 같습니다. **재시도 때는 처음 만든 본문을 그대로 다시 보내세요.** 시각이나 metadata를 다시 만들면 409가 납니다.

### 10.2 재시도는 외부 서비스의 책임

BTS는 받지 못한 이벤트를 다시 요청하지 않습니다. 권장 구성(Demo의 Outbox 방식):

```mermaid
sequenceDiagram
    participant T as 예매 트랜잭션
    participant O as 전송 대기 저장소
    participant W as 전송 워커
    participant B as BTS
    T->>O: 예매 확정과 같은 트랜잭션으로 이벤트 저장 (externalEventId 확정)
    loop 주기적
        W->>O: 미전송 건 조회
        W->>B: POST /events (저장된 본문 그대로)
        alt 200 / 201
            W->>O: 전송 완료
        else 5xx · 타임아웃 · 연결 실패
            W->>O: 지수 백오프 후 재시도
        else 4xx
            W->>O: 실패로 표시, 원인 확인 (재시도해도 같은 결과)
        end
    end
```

| 응답 | 처리 |
|---|---|
| 200, 201 | 성공. 둘 다 전송 완료로 처리 |
| 5xx, 타임아웃, 연결 실패 | 같은 본문으로 재시도 |
| 400 | 본문 오류. 재시도하지 말고 수정 |
| 401, 403 | 키 또는 serviceId 설정 오류 |
| 404 `USER_NOT_FOUND` | BTS `userId` 매핑 오류. 사용자 등록부터 확인 |
| 409 | 같은 키로 다른 내용을 보냄. 멱등 키 생성 방식 확인 |

Demo의 기준값(참고): 연결 2초 · 요청 3초 타임아웃, 5초 주기 워커, 최대 8회 시도, 대기 2~128초, 4xx는 즉시 실패 처리.

### 10.3 BTS 장애 시 사용자 흐름

정책 결정은 동기 호출이라 BTS가 응답하지 않을 때의 동작을 정해야 합니다. BTS가 정해 주지 않습니다.

| 지점 | Demo의 선택 | 이유 |
|---|---|---|
| 대기열 입장 | 거부(503, fail-closed) | 판정 없이 입장시키면 제재가 무력화됨 |
| 좌석 선점 | 허용(fail-open) | 이미 대기열을 통과한 사용자의 예매를 막지 않음 |
| 이벤트 · 적용 결과 전송 | 사용자 흐름과 무관(비동기) | 전송 실패가 예매를 막지 않음 |

- 정책 호출에는 짧은 타임아웃을 두세요. BTS에 상태 확인(health) 엔드포인트는 없습니다 **[미구현]**.
- **429는 재시도 대상입니다.** `Retry-After`(초)만큼 기다린 뒤 같은 요청을 보내고, 재시도 횟수 한도에 넣지 않는 것을 권장합니다(넣으면 요청이 몰린 시간에 이벤트가 실패로 버려집니다). 앞단 프록시의 429는 본문이 JSON이 아닐 수 있으므로 상태 코드로 판단합니다.
- AI 서버가 죽어도 BTS API는 동작합니다. 평가만 멈추고 마지막 점수로 정책을 결정하며, 복구되면 밀린 사용자를 이어서 평가합니다.
- 관람 이력 반영은 이벤트 저장과 한 트랜잭션입니다. 실패하면 이벤트도 저장되지 않으므로 재전송하면 다시 처리됩니다.

---

## 11. 외부 서비스 요구사항 및 제한 사항

### 11.1 Demo Ticketing 종속성

| 확인 항목 | 결과 |
|---|---|
| BTS 백엔드 코드의 Demo 전용 하드코딩 | **없음.** `backend/src/main`에 `demo` 문자열이 없고, 서비스 ID는 전부 설정과 요청에서 옵니다 |
| 외부 서비스 DB 구조 의존 | **없음.** BTS는 외부 DB에 접속하지 않습니다. 외부 ID(`externalUserId`, `concertId`, `bookingId`, `ticketId`)는 길이 제한만 있는 불투명한 문자열입니다 |
| 언어 · 프레임워크 | 제한 없음. Demo(Java)와 Showcase 시드 스크립트(Python)가 같은 API를 호출합니다 |
| Demo의 예매 흐름을 전제한 부분 | `BOOKING_ATTEMPT`의 `stage` 값 7개와 정책 `context` 2개가 "대기열 → 좌석 → 결제" 흐름을 기준으로 고정돼 있습니다. 흐름이 다른 서비스는 가장 가까운 값에 맞춰야 합니다 |
| 대시보드 프런트엔드 | 서비스 ID를 로그인 때 입력받습니다. Demo 고정값 없음 |

### 11.2 기능별 구현 위치

| 기능 | 위치 |
|---|---|
| 사용자 · 이벤트 · 공연 저장, Feature 집계, AI 평가, Credit, 정책 결정, 적용 기록 저장, 관리자 조회 | **BTS 공통 모듈** |
| 대기열(일반 · 후순위), 좌석 선점, 결제 | 외부 서비스 (Demo 구현) |
| CAPTCHA 발급 · 검증(hCaptcha 등) | 외부 서비스 (Demo 구현) |
| Outbox, 재시도, 사용자 UUID 매핑 | 외부 서비스 (Demo 구현) |
| **TOTP 기반 동적 QR, 기기 바인딩, 2단계 검표** | **Demo Ticketing 구현.** BTS는 검증에 관여하지 않고, 검표 성공 뒤 `CHECK_IN` 이벤트 1건만 받습니다 |
| 클라이언트 IP 판별, 결제 식별자 생성 | 외부 서비스 |

동적 QR과 기기 바인딩은 BTS가 제공하는 기능이 아닙니다. 외부 서비스는 자체 검표 방식(바코드, 수동 확인 등)을 쓰고 성공 시 `CHECK_IN`만 보내면 됩니다. `metadata.deviceChanged`는 저장만 되고 평가에 쓰이지 않습니다.

### 11.3 외부 서비스에 반드시 필요한 것

1. 서버에서 BTS로 나가는 HTTPS 호출과 키 보관
2. 회원별 BTS `userId` 저장
3. 예매 시도를 묶는 `attemptId`(UUID) 생성과 `BOOKING_ATTEMPT` 전송 — 없으면 AI 평가가 되지 않습니다
4. 안정적인 `bookingId`, `ticketId`와 이벤트별 고유 `externalEventId`
5. 실패한 전송을 보관하고 재시도하는 수단
6. `REQUIRE_CAPTCHA`, `DELAY`, `RESTRICT`를 집행할 수단(CAPTCHA, 대기 · 후순위, 차단)
7. 검표 결과 전송(관람 이력을 쓰는 경우)
8. 실제 클라이언트 IP와 가명 결제 식별자

### 11.4 현재 지원하지 않는 것

| 항목 | 현재 상태 |
|---|---|
| 서비스 셀프 등록, 키 발급 · 회전 API | 없음. 환경변수 수정 + 재시작. 서비스당 키 1개라 회전 시 구 · 신 키를 동시에 쓸 수 없음 |
| SDK, OpenAPI(Swagger) 문서 | 없음 |
| Webhook · 푸시 | 없음. 외부 서비스가 필요할 때 조회 |
| 이벤트 배치 전송 | 없음 |
| 서비스별 한도 설정 | 없음. 요청 제한 한도는 전 서비스 공통 |
| health 엔드포인트 | 없음 |
| 이벤트 · 사용자 삭제, 사용자 상태 변경 | 없음. `accountStatus`는 등록 때 저장만 되고 정책 판정에 쓰이지 않음 |
| 공연 삭제 · 취소 동기화 | 없음 |
| 서비스별 정책 기준 · 모델 | 없음. 전 서비스 공통 |
| `DELAY` 지연 시간 등 조치 파라미터 | 없음 |
| 자동 취소(`AUTO_CANCELLED`) 반영 | 이벤트 경로 없음 |
| 서비스 간 위험 정보 공유 | 없음 (격리의 결과) |
| 물리적 테넌트 분리 | 없음. 같은 DB, 같은 스케줄러 |
| 대량 데이터 성능 | 카드 · IP · 공연 집계는 `metadata`에서 뽑은 조회 키(생성 칼럼 `meta_*`)의 인덱스로 해당 값의 이벤트만 읽습니다(#81). 사용자 복합 정렬, 대시보드 전체 집계는 운영 규모 실행 계획을 확인하지 않았습니다 |
| 실데이터 정확도 | 모델은 합성 데이터로만 학습 |

---

## 12. 최소 연동 예제

표준 라이브러리만 쓰는 Python 예입니다. 키는 환경변수에서 읽습니다.

```python
import json, os, uuid, urllib.request, urllib.error
from datetime import datetime, timezone

BASE = os.environ["BTS_BASE_URL"]        # 예: https://bts.example.com
SERVICE_ID = os.environ["BTS_SERVICE_ID"]
KEY = os.environ["BTS_API_KEY"]          # 코드 · 로그 · Git에 남기지 않습니다

def call(method, path, body=None):
    req = urllib.request.Request(BASE + path, method=method,
        data=None if body is None else json.dumps(body).encode(),
        headers={"X-API-Key": KEY, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=3) as res:
            return res.status, json.load(res)
    except urllib.error.HTTPError as e:
        return e.code, json.load(e)

def now():  # UTC, 밀리초
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")

# 1) 공연 등록
call("PUT", "/api/v1/concerts/c1", {"name": "Sample Concert", "venue": "Seoul Hall",
     "startsAt": "2026-12-20T19:00:00+09:00", "endsAt": "2026-12-20T21:00:00+09:00"})

# 2) 사용자 등록 → UUID를 회원 테이블에 저장
_, r = call("POST", "/api/v1/users", {"serviceId": SERVICE_ID, "externalUserId": "member-1001"})
user_id = r["data"]["userId"]

# 3) 대기열 입장 직전 정책 결정
_, r = call("POST", f"/api/v1/users/{user_id}/policy-decisions", {"context": "QUEUE_JOIN", "concertId": "c1"})
action, decision_id = r["data"]["action"], r["data"]["decisionId"]

# 4) 예매 시도 시작 이벤트 (실서비스에서는 본문을 저장해 두고 워커가 전송)
attempt_id, at = str(uuid.uuid4()), now()
call("POST", "/api/v1/events", {"serviceId": SERVICE_ID, "externalEventId": str(uuid.uuid4()),
     "userId": user_id, "eventType": "BOOKING_ATTEMPT", "occurredAt": at,
     "metadata": {"attemptId": attempt_id, "transitionId": f"{attempt_id}:1", "concertId": "c1",
                  "stage": "STARTED", "status": "ENTERED", "sequence": 1, "source": "SERVER",
                  "recordedAt": at, "ipAddress": "<가명화한 클라이언트 IP>"}})

# 5) 예매 확정 이벤트
call("POST", "/api/v1/events", {"serviceId": SERVICE_ID, "externalEventId": str(uuid.uuid4()),
     "userId": user_id, "eventType": "BOOKING", "bookingId": "b-5001", "occurredAt": now(),
     "metadata": {"concertId": "c1", "ticketIds": ["t-9001"], "attemptId": attempt_id,
                  "performanceStartsAt": "2026-12-20T10:00:00Z", "performanceEndsAt": "2026-12-20T12:00:00Z",
                  "paymentIdentifier": "<가명 결제 식별자>", "ipAddress": "<가명화한 클라이언트 IP>"}})

# 6) CAPTCHA를 실제로 요구했다면 적용 결과 보고
if action == "REQUIRE_CAPTCHA":
    call("POST", "/api/v1/policy-applications", {"serviceId": SERVICE_ID,
         "externalApplicationId": f"pa-{decision_id}-CHALLENGED", "userId": user_id,
         "decisionId": decision_id, "concertId": "c1", "action": action,
         "result": "CHALLENGED", "appliedAt": now()})

# 7) 검표 성공 시
call("POST", "/api/v1/events", {"serviceId": SERVICE_ID, "externalEventId": str(uuid.uuid4()),
     "userId": user_id, "eventType": "CHECK_IN", "ticketId": "t-9001", "bookingId": "b-5001",
     "occurredAt": now(), "metadata": {"concertId": "c1"}})
```

---

## 13. 연동 검증 결과

### 13.1 결론

**Demo Ticketing이 아닌 외부 서비스도 현재 구현으로 연동할 수 있습니다.**
Demo 코드를 전혀 쓰지 않는 독립 클라이언트가 서비스 ID 2개로 BTS REST API만 호출해, 등록 → 이벤트 → 실제 AI 평가 → Credit → 정책 결정 → 적용 결과 기록 → 관리자 조회까지 전 구간을 통과했고, 두 서비스의 데이터가 섞이지 않는 것을 확인했습니다(50개 검사 전부 통과).

이 결론의 범위는 다음과 같습니다.

- 확인한 것: **BTS 쪽 API 계약과 격리**가 Demo 없이 동작한다는 것.
- 확인하지 않은 것: **실제 외부 티켓팅 시스템에서의 제재 집행.** 테스트 클라이언트는 "지연시켰다"고 가정하고 결과만 보고했습니다. 대기열, CAPTCHA, 차단은 구현하지도 실행하지도 않았습니다. 실제 집행까지 확인된 것은 Demo Ticketing뿐입니다.

### 13.2 독립 연동 테스트

| 항목 | 내용 |
|---|---|
| 스크립트 | `backend/scripts/external-integration/external_integration_test.py` (Python 표준 라이브러리만 사용) |
| 실행기 | `backend/scripts/external-integration/Run-ExternalIntegrationTest.ps1` |
| 실행일 | 2026-11-30과 2026-12-01에 각 1회. 두 번 모두 50/50 통과. 아래 수치는 첫 실행 값이며, 두 번째 실행에서 출력을 확인한 값(시도 12건 사용자의 점수 · Credit · 정책, 서비스 B 사용자의 점수)은 같았음 |
| 다른 저장소 의존 | 실행기는 demo-ticketing의 `e2e/compose.yaml`(BTS MySQL 정의)과 ticket-fds-ai의 `.venv` · `models/behavior_model.joblib`이 로컬에 있어야 함. 기본 경로는 이 저장소와 같은 상위 폴더의 `demo-ticketing`, `ai`. Demo의 애플리케이션 코드는 쓰지 않음 |
| BTS | 이 브랜치의 백엔드(`gradlew bootRun`), `AI_ENABLED=true`, `AI_POLL_MS=5000` |
| DB | demo-ticketing `e2e/compose.yaml`의 **BTS MySQL만** 기동(tmpfs, `schema.sql`). Demo 백엔드 · Demo DB · Redis는 띄우지 않음 |
| AI | ticket-fds-ai 실제 모델 `fds-if-v4.0.0`(uvicorn). 모델 · 정책 기준 변경 없음 |
| 서비스 | `it-svc-a`, `it-svc-b`와 각각의 서비스 키, 서비스별 범위 관리자 키 |
| 데이터 | 서비스당 사용자 3명, 공연 1개, 이벤트 총 30건 미만 |
| 정리 | 종료 시 프로세스 종료, 컨테이너 · 네트워크 삭제. Dev(`fairticket-mysql`) · Showcase DB는 사용하지 않음. e2e 컨테이너(`cdbts-e2e-*`)가 이미 있거나 포트가 사용 중이면 실행을 거부함. BTS · AI 로그는 저장소 밖 임시 폴더(`%TEMP%\bts-external-it-*`)에 남으므로 필요 없으면 삭제 |

AI 점수와 Credit은 DB에 넣지 않았습니다. 이벤트만 API로 보내고 스케줄러 → ticket-fds-ai → Credit 재산출이 만든 결과를 관리자 API로 읽었습니다. 키는 실행마다 새로 만들어 메모리와 환경변수로만 전달하며 파일로 남기지 않습니다.

```powershell
# backend/ 에서. Docker Desktop 실행, ticket-fds-ai의 .venv와 모델 번들이 있어야 합니다.
.\scripts\external-integration\Run-ExternalIntegrationTest.ps1
# 저장소 위치가 다르면: -DemoRepo <demo-ticketing 경로> -AiRepo <ai 경로>
```

이미 떠 있는 격리 환경에 직접 돌릴 때는 `BTS_BASE_URL`, `IT_SERVICE_A_ID`, `IT_SERVICE_A_KEY`, `IT_ADMIN_A_KEY`, `IT_SERVICE_B_ID`, `IT_SERVICE_B_KEY`, `IT_ADMIN_B_KEY`를 설정하고 `python external_integration_test.py`를 실행합니다. 사용자와 이벤트를 만들기 때문에 **Dev · Showcase BTS에는 실행하지 않습니다.**

시나리오: 두 서비스가 같은 `externalUserId`, 같은 `concertId`, 같은 결제 식별자 · IP 문자열을 씁니다. 서비스 A는 2계정, 서비스 B는 3계정이 그 결제 식별자 · IP로 예매합니다. 서비스 A의 한 사용자는 0.3초 간격으로 예매 시도 12건을 보냅니다.

| # | 검증 항목 | 결과 | 확인된 내용 |
|---|---|---|---|
| T01 | 서로 다른 두 서비스 ID · 키 | 통과 (2/2) | 두 키 모두 인증. 키 없음 · 미등록 키는 401 |
| T02 | 같은 `externalUserId` 등록 | 통과 (4/4) | 서비스마다 다른 BTS `userId`, 각자 Credit 50. 재등록은 200으로 같은 사용자 |
| T03 | 사용자 · 공연 등록 | 통과 (1/1) | 두 서비스가 같은 `concertId`로 각자 등록 |
| T04 | 원시 행동 이벤트 | 통과 (4/4) | BOOKING · BOOKING_ATTEMPT 23건 201, 재전송 200, 내용 변경 409, 필수 metadata 누락 400, CHECK_IN으로 티켓 `COMPLETED` |
| T05 | 카드 · IP Feature 격리 | 통과 (3/3) | A 사용자 `cardReuseCount` 2 / `ipBookingDensity` 2, B 사용자 3 / 3 (합친 5가 아님). 카드 공유 룰 입력도 A는 2계정 |
| T06 | 실제 AI 평가 · Credit | 통과 (6/6) | 아래 수치 |
| T07 | 정책 결정 | 통과 (4/4) | 시도 12건 사용자 `DELAY`, 일반 사용자 `ALLOW`. 응답이 정책 표와 일치. 잘못된 `context`는 400 `INVALID_CONTEXT` |
| T08 | 모의 집행 + 적용 결과 API | 통과 (3/3) | `DELAYED` 기록 201, 재전송 200, 결정과 다른 action 409, `ALLOW` 400 |
| T09 | 서비스별 관리자 조회 | 통과 (5/5) | 관리자마다 자기 서비스 사용자 3명 · 이벤트 수만 조회. 같은 `concertId`가 서비스별 공연으로 조회됨. 제재 통계는 A만 `recorded = true` |
| T10 | 다른 서비스 데이터 접근 차단 | 통과 (18/18) | 아래 목록 |

T06에서 파이프라인이 만든 값:

| 사용자 | BTS가 계산한 Feature | 이상 점수 | Credit | 정책 |
|---|---|---|---|---|
| A: 0.3초 간격 시도 12건 | `bookingCount` 12, 평균 간격 0.3초, 분산 ≈ 0, 카드 2, IP 2 | 0.803575 | 50 → 11 (`HIGH_RISK`) | `DELAY` |
| A: 시도 1건 + 예매 1건, 공유 없음 | `bookingCount` 1, 간격 · 분산 null, 카드 1, IP 1 | 0.008795 | 50 | `ALLOW` |
| B: 같은 `externalUserId`, 시도 1건 + 예매 1건, 3계정 공유 | `bookingCount` 1, 간격 · 분산 null, 카드 3, IP 3 | 0.580672 | 39 | (요청하지 않음) |

첫 번째 사용자의 Credit 11은 BaseCredit 50 − (AI 감점 24.29 + 카드 5 + IP 5 + 간격 분산 5)이며, 응답의 산출 근거가 7.1의 식과 일치했습니다.

T10에서 확인한 차단(모두 기대한 상태 코드):

- 서비스 B의 키로 A 사용자의 조회 · Credit · 이벤트 · 예매 이력 · Credit 재평가 → 404
- B의 키로 A 사용자의 정책 결정 요청 → 404(작성 당시 403, 이후 404로 통일), A 사용자에게 이벤트 전송 → 404
- B의 키로 `serviceId`를 A로 적은 이벤트 · 사용자 등록 → 403
- B의 키로 A의 정책 결정에 적용 결과 연결 → 404
- B의 관리자 키로 서비스 A 선택 · A의 공연 조회 → 403, A 사용자 조회 → 404
- 서비스 키로 관리자 API, 관리자 키로 서비스 API → 403
- B의 사용자 목록 · 예매 시도 조회에 A의 데이터 없음
- A 사용자에게 내려진 `DELAY`가 같은 `externalUserId`의 B 사용자에게 보이지 않음

### 13.3 기존 테스트로 확인돼 있던 항목

이번에 다시 실행하지 않았습니다. 저장소의 테스트 코드와 결과 문서가 근거입니다.

| 항목 | 근거 |
|---|---|
| 키 누락 · 오류 · 복수 헤더 거부 | `ApiKeyAuthenticatorTests`, `UserApiMySqlTests`, `EventApiMySqlTests` |
| 다른 서비스 사용자 숨김, serviceId 불일치 거부 | `UserApiMySqlTests`, `EventApiMySqlTests`, `BookingHistoryMySqlTests`, `AdminQueryStorageMySqlTests`, `CreditEvaluationApiIntegrationTest`, `PolicyDecisionApiIntegrationTest` |
| 공연의 서비스별 분리, 관리자 범위 제한 | `ConcertApiMySqlTests`, `QueryApiMySqlTests`, `AdminApiKeyAuthenticatorTests` |
| 이벤트 멱등성 · 동시 요청 | `EventApiMySqlTests` |
| 정책 적용 기록의 결과 조합(`CHALLENGED` / `PASSED` / `FAILED` / `BLOCKED`) · 멱등성 | `AdminQueryStorageMySqlTests` |
| Feature 계산 규칙, 평가 커서 | `FeatureAggregationServiceTest`, `RiskAssessmentCursorMySqlTests` |
| 관람 이력 · 노쇼 · 지연 도착 정정 | `BookingHistoryMySqlTests` |
| AI 장애 시 재시도 | `RiskAssessmentServiceTest` |
| Demo ↔ BTS 전 구간, BTS 장애 · 재전송 | demo-ticketing `docs/e2e-result-2026-11-19.md` (29/29) |
| 검표 → CHECK_IN → BTS | demo-ticketing `docs/checkin-e2e-result-2026-11-22.md` (70/70) |
| 실제 제재 집행(CAPTCHA, 후순위 대기열, 차단) | Demo Ticketing 구현과 그 e2e 시나리오 |

### 13.4 이번 테스트에서 새로 확인된 항목

| 항목 | 이전 상태 |
|---|---|
| 한 BTS에 서비스 2개를 등록해 동시에 운영 | 실행 기록 없음 |
| 같은 `externalUserId`가 서비스별로 다른 사용자가 됨 | 테스트 없음 |
| 카드 공유 · IP 밀집도가 실제 DB에서 서비스별로 집계됨 | 단위 테스트(모의 저장소)만 있었음 |
| `demo-ticketing`이 아닌 서비스 ID로 AI 평가 · Credit · 정책 결정 전 구간 | Demo 서비스 ID로만 확인 |
| 범위 관리자 키 2개가 각자 자기 서비스만 조회 | 임의 서비스 1개 단위로만 확인 |
| Java가 아닌 클라이언트가 별도 서비스 ID로 전체 API 호출 | Showcase 시드(Python)는 `demo-ticketing` ID를 사용 |
| 결제 식별자 · IP에 가명 토큰 문자열을 써도 Feature가 계산됨 | 실행 기록 없음 |

### 13.5 확인하지 못한 항목

| 항목 | 이유 |
|---|---|
| 실제 외부 티켓팅 시스템에서의 제재 집행 | 테스트 클라이언트가 모의 처리 |
| 두 번째 서비스에서의 `REQUIRE_CAPTCHA` · `RESTRICT` 적용 결과 | 이번 시나리오의 결정이 `DELAY`였음. 결과 조합 검증은 기존 테스트에만 있음 |
| CANCEL, NO_SHOW를 두 번째 서비스로 전송 | 기존 테스트로 검증돼 반복하지 않음 |
| 독립 클라이언트의 BTS 장애 시 재시도 | 클라이언트에 Outbox를 구현하지 않음 |
| 새 서비스 ID로 관리자 대시보드 화면 확인 | API 응답만 확인. 프런트엔드는 띄우지 않음 |
| 서비스가 많을 때의 평가 지연, 부하 | 부하 테스트는 범위 밖 |
| 운영 중 키 교체, HTTPS 배포 구성 | 로컬 루프백 환경 |
| 실제 서비스 트래픽에서의 탐지 정확도 | 모델이 합성 데이터로만 학습 |

### 13.6 테스트에서 관찰한 점

- **공유만으로 탐지된 사용자**: 서비스 B의 사용자는 예매 시도 1건 · 예매 1건뿐이었지만, 3계정이 같은 결제 식별자와 IP를 썼다는 이유로 이상 점수 0.58, Credit 39가 되었습니다. 이 상태에서 정책을 요청하면 `REQUIRE_CAPTCHA`에 해당합니다. 가족 카드나 공용 네트워크(회사, 학교, 통신사 NAT)를 쓰는 정상 사용자가 같은 판정을 받을 수 있습니다. 외부 서비스는 실제 클라이언트 IP를 정확히 보내야 하고, 초기에는 `REQUIRE_CAPTCHA` 수준의 조치부터 적용하는 것이 안전합니다.
- **평가 주기**: 테스트는 `AI_POLL_MS=5000`으로 실행했습니다. 기본 설정(60초)에서는 점수와 Credit 반영이 그만큼 늦습니다. 반영 시간을 따로 측정하지는 않았습니다.

### 13.7 문서 정합성

이번에 이 저장소에서 고친 부분:

| 문서 | 수정 |
|---|---|
| [api-spec.md](api-spec.md) | `eventType`에 `BOOKING_ATTEMPT` 추가, BOOKING_ATTEMPT metadata 명세, 외부 서비스가 제공하는 metadata 표, 가명 결제 식별자 · IP 요구사항, 정책 결정 API(`context`, 응답, 오류 코드) 추가, 사용자 이벤트 조회의 `eventType` 필터 값 |
| [ai-design.md](ai-design.md) | "Demo는 BOOKING에만 IP를 넣는다"는 설명을 현재 동작으로 수정 |

다른 저장소 문서에 남아 있는 불일치(이 브랜치에서 수정하지 않음):

| 문서 | 내용 | 실제 구현 |
|---|---|---|
| ticket-fds-ai `README.md`, `docs/docker_and_integration.md` | BTS 백엔드에 AI 호출 코드가 아직 없다고 적음 | `AiInferenceClient`가 `/predict/batch`를 호출 |
| ticket-fds-ai `docs/samples/golden/*` | 골든 샘플 | 예전 7개 Feature 기준. 현재 6개 Feature용 샘플 없음 |
| ticket-fds-ai `docs/inference_benchmark.md` | 추론 성능 | 예전 모델로 측정한 값 |
| demo-ticketing `docs/bts-integration.md` | 백오프 "최대 300초" | 8회 제한 때문에 실제 최대 128초. 이후 Demo가 429를 재시도하도록 바뀌며 문서도 갱신됨 |
| demo-ticketing `docs/bts-integration.md` 설정 표, `backend/.env.example` | `TRUSTED_PROXIES`, `TEST_PAYMENT_IDENTIFIERS` 누락 | 코드에서 사용 |
| demo-ticketing `docs/checkin-e2e-result-2026-11-22.md` | CHECK_IN이 `booking_history`에 반영되지 않는다고 적음 | 이후 #56에서 반영하도록 구현됨 |

[erd.md](erd.md)의 테이블 · 제약 설명은 `backend/db/schema.sql`과 맞습니다.

### 13.8 별도 이슈로 다룰 문제

이번 작업에서는 코드, 스키마, 인덱스, 정책 기준을 바꾸지 않았습니다.

| 분류 | 문제 | 제안 |
|---|---|---|
| 보안 | ~~결제 식별자 · IP 원문 저장~~ → BTS가 저장 전에 HMAC 토큰으로 가명화(`BTS_PSEUDONYM_KEY`, 기존 데이터는 `BTS_PSEUDONYM_BACKFILL`). 이벤트 삭제 API는 여전히 없음 | 삭제 요청 대응 수단 |
| 보안 | ~~정책 결정 요청만 403~~ → 404 `USER_NOT_FOUND`로 통일 | 해결 |
| 보안 | ~~서비스당 키 1개~~ → 키 2개 허용(교체용). ~~요청 제한 없음~~ → 서비스 키별 요청 제한(429 + `Retry-After`). Demo는 429를 시도 횟수에 넣지 않고 재시도 | 해결. 서비스별 한도 설정은 필요 시 추가 |
| 성능 | ~~카드 · IP · 공연 집계가 `metadata` JSON을 조회. Showcase에서만 인덱스 2개를 수동 추가~~ → 운영 스키마에 조회 키 생성 칼럼과 인덱스 3개(`behavior_event_index_19~21`), 기존 DB는 `db/manual/081` | 해결 |
| 성능 | AI 스케줄러가 전 서비스 공용(주기당 최대 500명)이고 노쇼 판정과 스레드를 같이 씀 | 서비스별 공정 배분, 스레드 분리 |
| 탐지 품질 | 카드 · IP 공유만으로 일반 사용자가 탐지됨(13.6) | 실데이터 검증, 공유 신호의 가중 재검토 |
| 기능 | `AUTO_CANCELLED` 이벤트 경로, 공연 취소 동기화, 사용자 상태 변경 없음 | 필요 시 계약 추가 |
| 편의 | health 엔드포인트, OpenAPI 문서, 이벤트 배치 API, 현재 Feature 기준 골든 샘플 없음 | 연동 편의 개선 |

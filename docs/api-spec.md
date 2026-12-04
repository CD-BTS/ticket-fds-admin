# 사용자 등록 및 조회 API

사용자 API의 기본 경로는 `/api/v1/users`입니다. User/Event 최상위 JSON 필드는 camelCase만 지원하며 기존 snake_case 요청에 대한 alias는 제공하지 않습니다. DB 컬럼명은 snake_case를 유지합니다. metadata 내부 키는 변환하지 않고 원본 그대로 저장·반환합니다. 기존 `common`의 `ApiResponse`, `ApiException`, `GlobalExceptionHandler`를 사용합니다.

## API Key 인증

모든 사용자 API 요청에 서비스에 발급한 `X-API-Key`가 필요합니다. 누락·빈 값·잘못된 키·여러 개의 헤더 값은 HTTP 401 / `UNAUTHORIZED`로 거부합니다.

서버 환경변수 `BTS_API_KEY_HASHES`에 서비스 ID와 API Key의 SHA-256 해시를 매핑한 JSON 객체를 설정합니다. 실제 API Key 원문은 서버 설정 파일이나 Git에 저장하지 않습니다. 미설정 또는 `{}`이면 모든 사용자 API 요청을 거부합니다. 형식이 잘못되었거나 같은 해시가 두 번 나오면(서비스 간, 같은 서비스 안 모두) 시작에 실패합니다.

```text
BTS_API_KEY_HASHES={"ticket-service-a":"<발급 키의 64자리 SHA-256 해시>"}
# 키 교체 중에는 서비스마다 해시를 2개까지 둘 수 있습니다.
BTS_API_KEY_HASHES={"ticket-service-a":["<새 키 해시>","<이전 키 해시>"]}
```

키는 충분히 긴 암호학적 난수로 발급하고, 서비스에 별도 안전한 경로로 전달합니다. HTTP 요청은 운영 환경에서 HTTPS를 사용하며 프록시와 애플리케이션 로그에 `X-API-Key`를 기록하지 않습니다. 서비스당 활성 키는 최대 2개입니다. 교체 절차: ① 새 키 해시를 배열에 추가하고 재시작 → ② 서비스가 새 키로 전환 → ③ 이전 키 해시를 지우고 재시작. 두 단계 모두 재시작이 필요하지만 그 사이 두 키가 모두 통하므로 요청이 끊기지 않습니다. 서비스 키별 요청 제한이 있습니다(토큰 버킷, 기본 초당 100개·순간 200개, `BTS_RATE_LIMIT_PER_SECOND`·`BTS_RATE_LIMIT_BURST`). 넘으면 HTTP 429 / `TOO_MANY_REQUESTS`와 `Retry-After`(초) 헤더로 응답하며 요청은 처리하지 않습니다. 클라이언트는 `Retry-After`만큼 기다린 뒤 같은 요청을 다시 보냅니다(이벤트 재전송은 멱등). 인증에 실패한 요청과 관리자 요청은 세지 않습니다. BTS 인스턴스마다 따로 셉니다.

인증 필터는 키 원문을 요청의 서비스 정보로 전달하지 않고, 인증된 서비스 ID만 전달합니다. 요청 본문의 `serviceId`는 이 서비스 ID와 정확히 일치해야 합니다. 서비스 ID는 등록 설정과 동일한 대소문자를 사용합니다.

## POST /api/v1/users

```http
POST /api/v1/users
Content-Type: application/json
X-API-Key: <서비스에 발급한 키>
```

```json
{
  "serviceId": "ticket-service-a",
  "externalUserId": "external-user-123",
  "accountStatus": "ACTIVE"
}
```

| 필드 | 조건 |
| --- | --- |
| serviceId | 공백만으로 구성될 수 없는 문자열, 최대 50자, 인증 서비스와 일치 |
| externalUserId | 공백만으로 구성될 수 없는 문자열, 최대 100자 |
| accountStatus | 선택, ACTIVE/SUSPENDED만 허용, 생략 또는 null이면 ACTIVE |

입력값은 임의로 대소문자 변경이나 trim을 하지 않습니다. 중복 판정은 기존 MySQL UNIQUE 제약의 문자열 비교 규칙을 따릅니다.

신규 등록은 HTTP 201 / `COMMON_201`입니다. UUID 문자열 기반 내부 사용자 ID를 생성하고 신규 계정에 요청의 accountStatus를 반영하며 기존 Entity 기본값으로 Credit 50 / BASE를 동일 트랜잭션에서 저장합니다. 초기값 50은 Credit 정책 값이며 관람 이력이 없을 때의 BaseCredit과 같습니다(#56에서 70 → 50으로 정책에 맞춤).

```json
{
  "success": true,
  "code": "COMMON_201",
  "data": {
    "userId": "c4825ba5-5692-44eb-9882-a8abf733008e",
    "serviceId": "ticket-service-a",
    "externalUserId": "external-user-123",
    "accountStatus": "ACTIVE",
    "createdAt": "2026-10-10T18:00:00",
    "creditScore": 50,
    "tier": "BASE"
  },
  "message": "요청이 성공했습니다."
}
```

이미 등록된 `(serviceId, externalUserId)`는 HTTP 200 / `COMMON_200`과 기존 ID·현재 사용자 정보·현재 Credit을 반환합니다. 기존 상태·점수·등급·시각을 변경하지 않습니다. 재등록 요청의 accountStatus도 기존 상태를 변경하지 않습니다.

동시 등록은 DB UNIQUE 제약으로 보호합니다. 충돌한 등록 트랜잭션을 롤백한 뒤 별도의 트랜잭션에서 기존 사용자를 조회합니다. Credit 저장에 실패하면 계정 저장도 롤백됩니다. 중복 사용자로 복구할 수 없는 제약조건 오류는 409입니다.

## GET /api/v1/users/{userId}

```http
GET /api/v1/users/c4825ba5-5692-44eb-9882-a8abf733008e
X-API-Key: <동일 서비스의 키>
```

성공은 HTTP 200 / `COMMON_200`이며 사용자 상세 DTO를 반환합니다. userId는 공백만으로 구성될 수 없고 최대 50자입니다. 다른 서비스의 사용자와 존재하지 않는 사용자는 모두 동일한 404 응답입니다.

```json
{
  "success": false,
  "code": "USER_NOT_FOUND",
  "data": null,
  "message": "해당 사용자를 찾을 수 없습니다."
}
```


상세 조회의 data는 기존 사용자·Credit 필드에 다음 세 필드를 추가합니다. 등록 및 재등록 응답은 기존 UserResponse를 유지합니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| anomalyScore | number/null | 사용자의 최신 risk_assessment.anomaly_score |
| lastAssessedAt | string/null | 해당 Assessment의 assessed_at, 기존 LocalDateTime 직렬화 유지 |
| latestAction | string/null | 사용자의 최신 policy_decision.action |

Assessment는 assessed_at 내림차순, 같은 시각이면 assessment_id 내림차순으로 한 건을 선택합니다. Policy는 decided_at 내림차순, 같은 시각이면 decision_id 내림차순으로 한 건을 선택합니다. 두 이력은 독립적으로 조회하며, Policy가 최신 Assessment에 연결되어 있어야 한다는 조건은 추가하지 않습니다.

Assessment가 없으면 anomalyScore와 lastAssessedAt은 null, Policy가 없으면 latestAction은 null입니다. 세 필드는 null이어도 JSON에서 생략하지 않습니다. 데이터 조회 전에 기존 서비스별 사용자 접근 권한을 확인합니다. 관리자 인증이나 분석·정책 생성 기능은 추가하지 않습니다.

이력이 없는 사용자 응답 예시:

```json
{
  "success": true,
  "code": "COMMON_200",
  "data": {
    "userId": "c4825ba5-5692-44eb-9882-a8abf733008e",
    "serviceId": "ticket-service-a",
    "externalUserId": "external-user-123",
    "accountStatus": "ACTIVE",
    "createdAt": "2026-10-10T18:00:00",
    "creditScore": 50,
    "tier": "BASE",
    "anomalyScore": null,
    "lastAssessedAt": null,
    "latestAction": null
  },
  "message": "요청이 성공했습니다."
}
```

이력이 있는 경우의 추가 필드 예시:

```json
{
  "anomalyScore": 0.82,
  "lastAssessedAt": "2026-10-10T18:01:00",
  "latestAction": "REQUIRE_CAPTCHA"
}
```
응답에는 Entity 자체, API Key, API Key 해시 및 다른 사용자의 이력이 포함되지 않습니다.

## 오류

| 상황 | HTTP / code |
| --- | --- |
| 필수값·길이·JSON 오류 | 400 / INVALID_REQUEST |
| 키 누락·인증 실패 | 401 / UNAUTHORIZED |
| POST의 serviceId와 인증 서비스 불일치 | 403 / FORBIDDEN |
| 사용자 미존재·타 서비스 사용자 조회 | 404 / USER_NOT_FOUND |
| 중복으로 복구할 수 없는 DB 제약조건 충돌 | 409 / DATA_CONFLICT |
| 내부 오류·기존 계정에 Credit 없음 | 500 / INTERNAL_SERVER_ERROR |

기존 계정에 Credit이 없다면 자동으로 새 Credit을 생성하거나 점수를 초기화하지 않습니다. 데이터 정합성 확인이 필요합니다.

## 테스트

```powershell
.\gradlew.bat build
# 기존 DB_* 환경변수를 설정하고 테이블이 준비된 상태에서 실행
.\gradlew.bat mysqlTest --rerun-tasks
```

단위·MVC 테스트는 API 인증, 검증, 상태·응답 코드 및 서비스 접근 범위를 검증합니다. MySQL 테스트는 실제 등록·조회·재등록, 기존 Credit 유지, Credit 실패 롤백 및 병렬 등록을 검증합니다.

기존 트랜잭션 롤백 테스트를 유지합니다. 신규 사용자 API 테스트는 독립 트랜잭션으로 커밋되는 데이터를 검증하므로 실행마다 임의 서비스 ID를 만들고 해당 서비스의 사용자·Credit 행만 테스트 종료 시 정리합니다. DB 스키마·기존 사용자·Docker 볼륨은 변경하지 않습니다.

## 행동 이벤트 수집 — POST /api/v1/events

사용자 API와 동일한 `X-API-Key` 인증을 사용합니다. 인증 서비스와 본문의 `serviceId`가 다르면 403입니다. `userId` 필드가 누락되거나 null 또는 공백이면 400 / `INVALID_REQUEST`로 응답합니다. `userId`에 해당하는 사용자가 존재하지 않거나 타 서비스 소속이면 404 / `USER_NOT_FOUND`로 응답합니다.

```http
POST /api/v1/events
Content-Type: application/json
X-API-Key: <서비스에 발급한 키>
```

```json
{
  "serviceId": "ticket-service-a",
  "externalEventId": "booking-event-123",
  "userId": "c4825ba5-5692-44eb-9882-a8abf733008e",
  "eventType": "BOOKING",
  "bookingId": "booking-123",
  "occurredAt": "2026-09-13T16:53:52+00:00",
  "metadata": {
    "bookingDurationSeconds": 12.5,
    "deviceChanged": false
  }
}
```

| 필드 | 조건 |
| --- | --- |
| serviceId | 필수, 공백 불가, 최대 50자, 인증 서비스와 일치 |
| externalEventId | 필수, 공백 불가, 최대 100자 |
| userId | 필수, 공백 불가, 최대 50자, 같은 서비스의 BTS 사용자 |
| eventType | 필수, BOOKING / CANCEL / CHECK_IN / BOOKING_ATTEMPT만 허용 |
| bookingId | 최대 100자, BOOKING·CANCEL에서는 필수이며 공백 불가. BOOKING_ATTEMPT에서는 필요 없음 |
| ticketId | 최대 100자, CHECK_IN에서는 필수이며 공백 불가 |
| occurredAt | 필수, ISO 8601 문자열, UTC 오프셋 필수(Z, +00:00, +09:00 등), UTC 정규화 후 MySQL DATETIME 범위(1000~9999년), 소수 초는 밀리초(3자리)까지 허용하고 그보다 정밀한 0이 아닌 값은 거부 |
| metadata | 선택(BOOKING_ATTEMPT에서는 필수), JSON Object 또는 null, 추가 속성 허용, 중첩 객체·배열 지원 |
| metadata.bookingDurationSeconds | 제공 시 0 이상의 숫자. 문자열·boolean·null은 거부 |
| metadata.deviceChanged | 제공 시 boolean. 문자열·숫자·null은 거부 |

요청의 `occurredAt`은 UTC 오프셋을 포함해야 합니다. `2026-09-13T16:53:52+00:00`과 `2026-09-14T01:53:52+09:00`은 동일한 순간이며 둘 다 UTC `2026-09-13T16:53:52`로 저장하고, 응답은 `2026-09-13T16:53:52Z`로 반환합니다. 오프셋 없는 문자열과 유효하지 않은 날짜·오프셋은 400 / `INVALID_REQUEST`입니다. `behavior_event.occurred_at`은 `DATETIME(3)`이므로 소수 초는 밀리초까지 저장합니다(`.123Z` 허용). 밀리초보다 정밀한 0이 아닌 값(`.1234Z` 등)은 저장 시 반올림되어 재전송 비교가 어긋나므로 400이며, `.123000`처럼 밀리초 이하 자리가 0인 표현은 허용합니다. 기존 DB에는 `backend/db/manual/040-behavior-event-occurred-at-millis.sql`을 적용합니다. UTC 정규화 후 1000~9999년 범위를 벗어나도 400입니다. `occurredAt`은 실제 행동 발생 시각이며 서버 수신 시각으로 덮어쓰지 않습니다. 스키마·JPA의 `LocalDateTime` 매핑은 유지하고 저장 경계에서 `OffsetDateTime`을 UTC로 변환합니다. 사용자 생성·Assessment·Policy 등 다른 시간 컬럼의 정책은 변경하지 않습니다.

기존 행에는 KST 기준 값이 저장되어 있을 수 있습니다. 이번 변경은 기존 데이터를 수정하지 않습니다. UTC 계약 배포 전에 기존 행의 시간 기준과 전환 시점을 확인하고 별도 마이그레이션을 결정해야 합니다. 기존 KST 행을 UTC로 그대로 읽으면 응답 시각이 9시간 달라지고 동일 이벤트 재전송이 충돌할 수 있으며, 신·구 데이터 혼재는 시간 정렬과 Feature 집계에도 영향을 줍니다. 원본 시간 기준이 확인된 행만 별도 승인된 작업으로 변환해야 합니다.

신규 저장은 **201 / COMMON_201**입니다. eventId는 Java Long / MySQL BIGINT AUTO_INCREMENT에 대응하는 64비트 JSON 정수입니다. userId는 UUID 문자열이며 eventId로 바꾸거나 숫자로 변환하지 않습니다.

```json
{
  "success": true,
  "code": "COMMON_201",
  "data": {
    "eventId": 1,
    "serviceId": "ticket-service-a",
    "externalEventId": "booking-event-123",
    "userId": "c4825ba5-5692-44eb-9882-a8abf733008e",
    "eventType": "BOOKING",
    "bookingId": "booking-123",
    "ticketId": null,
    "occurredAt": "2026-09-13T16:53:52Z",
    "metadata": {
      "bookingDurationSeconds": 12.5,
      "deviceChanged": false
    }
  },
  "message": "요청이 성공했습니다."
}
```

멱등성 키는 `(serviceId, externalEventId)`입니다. 동일 키에서 사용자·유형·예약 ID·티켓 ID·발생 시각(UTC로 정규화한 동일 순간)·metadata가 같으면 **200 / COMMON_200**으로 기존 이벤트를 반환합니다. 하나라도 다르면 **409 / DATA_CONFLICT**이며 기존 데이터를 변경하지 않습니다. JSON 객체의 키 순서는 중첩 깊이와 관계없이 무시하며 배열 순서는 유지합니다. 숫자는 값으로 비교하므로 `1`과 `1.0`은 같습니다. metadata의 null과 빈 객체는 다릅니다. 문자열은 임의로 trim하거나 변경하지 않으며 멱등성 키의 조회는 기존 MySQL UNIQUE 제약의 문자열 비교 규칙을 따릅니다.

동시 요청은 기존 UNIQUE 제약으로 보호합니다. 충돌한 저장 트랜잭션의 롤백 후 새 트랜잭션에서 저장된 이벤트와 요청 내용을 비교하여 같은 정책을 적용합니다. 복구할 이벤트가 없는 DB 제약조건 충돌은 409입니다. 이번 API는 이벤트만 저장하며 Credit·위험·정책 데이터는 변경하지 않습니다.

| 오류 | HTTP / code |
| --- | --- |
| 필수값·유형·길이·날짜 형식·JSON 오류 | 400 / INVALID_REQUEST |
| API Key 누락·유효하지 않은 API Key·복수 키 헤더 | 401 / UNAUTHORIZED |
| 인증 서비스와 serviceId 불일치 | 403 / FORBIDDEN |
| 사용자 없음·타 서비스 사용자 | 404 / USER_NOT_FOUND |
| 동일 이벤트 식별자의 내용 충돌 | 409 / DATA_CONFLICT |
| 복구 불가능한 DB 제약조건 충돌 | 409 / DATA_CONFLICT |
| 예상하지 못한 내부 오류 | 500 / INTERNAL_SERVER_ERROR |

기존 `build` 및 `mysqlTest` 명령에 이벤트 테스트가 포함됩니다. MySQL 테스트는 BOOKING·CANCEL·CHECK_IN 저장, JSON과 발생 시각 조회, 재전송 및 내용 충돌, 인증·사용자 검증, 동일/다른 내용의 동시 요청을 검증합니다. 실행별 임의 서비스의 이벤트를 먼저 정리하고 해당 테스트 사용자·Credit을 정리합니다. 기존 데이터와 테이블·볼륨은 초기화하지 않습니다. AUTO_INCREMENT 번호는 테스트 실행 중 소비될 수 있습니다.

### BOOKING_ATTEMPT 이벤트

예매 시도의 단계 전환을 기록하는 이벤트입니다. AI Feature `bookingCount`, `avgBookingInterval`, `bookingIntervalVariance`가 이 이벤트로 계산되므로, 보내지 않는 서비스의 사용자는 AI 평가가 `INSUFFICIENT_DATA`로 끝납니다. 최상위 `bookingId`, `ticketId`는 필요 없고 `metadata`가 필수입니다. 아래 규칙을 하나라도 어기면 400 / `INVALID_REQUEST`입니다(`AttemptMetadata`).

| metadata 키 | 조건 |
| --- | --- |
| attemptId | 필수, 소문자 표준 형식 UUID 문자열. 한 번의 예매 시도 전체에 같은 값 |
| transitionId | 필수, 공백만으로 구성될 수 없는 문자열, 최대 100자 |
| concertId | 필수, 공백만으로 구성될 수 없는 문자열, 최대 50자 |
| stage | 필수, STARTED / CAPTCHA / QUEUE / SEAT_SELECTION / SEAT_HOLD / PAYMENT / COMPLETED |
| status | 필수, ENTERED / SUCCEEDED / REJECTED / FAILED / ABANDONED / EXPIRED |
| sequence | 필수, 1 이상의 정수 |
| source | 필수, SERVER 또는 CLIENT_REPORT |
| recordedAt | 필수, 오프셋을 포함한 ISO 8601 문자열 |
| bookingId | stage가 COMPLETED일 때 필수, 공백만으로 구성될 수 없는 문자열 |
| ipAddress | 선택, 문자열. Credit의 IP 집중도 룰 감점(최근 10분 같은 IP의 고유 시도 수)에 사용 |

- STARTED의 status는 ENTERED 또는 ABANDONED만 허용하고, STARTED / ENTERED는 sequence가 1이어야 합니다.
- COMPLETED의 status는 SUCCEEDED만 허용합니다.
- 한 시도의 단계 이벤트는 도착 순서와 관계없이 sequence가 가장 큰 이벤트를 마지막 상태로 봅니다.
- 멱등성 키와 재전송 규칙은 다른 이벤트와 같습니다.

```json
{
  "serviceId": "ticket-service-a",
  "externalEventId": "attempt-event-1",
  "userId": "c4825ba5-5692-44eb-9882-a8abf733008e",
  "eventType": "BOOKING_ATTEMPT",
  "occurredAt": "2026-11-24T05:00:00.123Z",
  "metadata": {
    "attemptId": "0b0f3c1e-6f0b-4c53-9a53-2f2b0a8a4d11",
    "transitionId": "0b0f3c1e-6f0b-4c53-9a53-2f2b0a8a4d11:1",
    "concertId": "c1",
    "stage": "STARTED",
    "status": "ENTERED",
    "sequence": 1,
    "source": "SERVER",
    "recordedAt": "2026-11-24T05:00:00.123Z"
  }
}
```

### 외부 서비스가 제공하는 metadata

아래 키는 형식상 선택이며 없어도 이벤트는 저장됩니다. 다만 해당 기능이 동작하지 않습니다. 이 표에 없는 키는 그대로 저장·반환만 합니다.

| metadata 키 | 이벤트 | 형식 | 쓰이는 곳 / 없을 때 |
| --- | --- | --- | --- |
| ticketIds | BOOKING, CANCEL | 문자열 배열, 각 100자 이하 | 티켓 단위 관람 이력. BOOKING에 없으면 이력을 만들지 않아 NO_SHOW 판정·Credit 반영이 되지 않음 |
| concertId | 전체 | 문자열, 50자 이하 | 공연별 관리자 통계, 공연 시각 조회. `PUT /api/v1/concerts/{concertId}`의 ID와 대소문자까지 같아야 함 |
| performanceStartsAt, performanceEndsAt | BOOKING, CHECK_IN | 오프셋을 포함한 ISO 8601 | 관람 이력의 공연 시각. 없으면 등록된 공연 정보를 쓰고, 종료 시각을 알 수 없으면 NO_SHOW 판정을 하지 않음 |
| paymentIdentifier | BOOKING | 문자열 | AI Feature `cardReuseCount`, 카드 공유 룰 감점. 없으면 1 / 감점 없음 |
| ipAddress | BOOKING | 문자열 | AI Feature `ipBookingDensity`. 없으면 1 |
| ipAddress | BOOKING_ATTEMPT | 문자열 | IP 집중도 룰 감점. 없으면 감점 없음 |
| bookingDurationSeconds, deviceChanged | 전체 | 0 이상의 숫자 / boolean | 형식만 검증하고 저장. 현재 Feature·Credit 계산에 쓰이지 않음 |

### 결제 식별자와 IP

- BTS는 `paymentIdentifier`와 `ipAddress`를 **같은 서비스 안에서 문자열이 일치하는지**로만 비교합니다. 형식을 해석하지 않습니다.
- `paymentIdentifier`에는 카드번호·계좌번호 원문을 넣지 않습니다. 같은 결제수단이면 계정이 달라도 항상 같은 값이 되는 **가명 식별자**(예: PG사의 결제수단 식별값을 서비스 비밀키로 HMAC한 값)를 외부 서비스가 만들어 보냅니다. 앞뒤 공백 없이 보냅니다.
- **BTS는 두 값을 저장 전에 가명 토큰으로 바꿉니다**(`BTS_PSEUDONYM_KEY` 설정 시). 토큰은 `ps1:` + HMAC-SHA256(서버 비밀키, `"{serviceId 바이트 수}:{serviceId}:{필드 이름}:{앞뒤 공백을 뗀 값}"`)의 16진수 64자입니다. `behavior_event.metadata`, 이벤트 등록 응답, 이벤트 조회 API, 관리자 조회에는 토큰만 남고 원문은 저장되지 않습니다. 같은 서비스·같은 값은 항상 같은 토큰이므로 Feature와 룰 감점 결과는 원문일 때와 같습니다. 이미 `ps1:`로 시작하는 값은 바꾸지 않습니다.
- 키를 설정하지 않으면(개발·테스트 기본값) 받은 그대로 저장하고 기동 시 경고를 남깁니다. 가명화 도입 전에 저장된 원문은 `BTS_PSEUDONYM_BACKFILL=true`로 한 번 변환합니다(`user_card` 해시도 함께 옮김). 가명화 전 원문으로 저장된 이벤트를 원문 그대로 재전송해도 같은 이벤트(200)로 처리합니다.
- 서버 가명화와 관계없이 외부 서비스도 카드번호·계좌번호 원문을 보내지 않습니다(전송 구간과 외부 서비스 로그 보호). 이벤트를 수정·삭제하는 API는 없습니다.
- `ipAddress`는 BOOKING과 BOOKING_ATTEMPT에서 같은 표기를 써야 합니다. 프록시 뒤에 있는 서비스는 실제 클라이언트 IP를 보내야 하며, 그러지 않으면 모든 계정이 같은 IP로 집계됩니다.
- 다른 서비스가 같은 값을 보내도 합산하지 않습니다.

## 공통 오류 코드 및 메시지

HTTP 상태와 애플리케이션 코드를 별도 필드로 관리합니다. 성공 코드는 `COMMON_200`, `COMMON_201`을 유지합니다. 사용자 미존재·타 서비스 사용자 접근은 `USER_NOT_FOUND`이며, 미등록 URL 등 Spring MVC의 일반 404는 `RESOURCE_NOT_FOUND`입니다. 중복으로 복구할 수 없는 DB 제약조건 충돌은 `DATA_CONFLICT`, 동일 이벤트 식별자에 대한 내용 충돌도 `DATA_CONFLICT`입니다. 아래 기본 매핑에 없는 MVC 오류도 원래 HTTP 상태를 유지하며, 5xx는 `INTERNAL_SERVER_ERROR`, 나머지는 `REQUEST_FAILED`를 반환합니다. 입력값 검증 실패의 필드별 상세 정보는 기존처럼 `data.errors`에 반환합니다.

| HTTP | code | message |
|---|---|---|
| 400 | INVALID_REQUEST | 요청 데이터가 올바르지 않습니다. |
| 401 | UNAUTHORIZED | 인증이 필요합니다. |
| 403 | FORBIDDEN | 접근 권한이 없습니다. |
| 404 | RESOURCE_NOT_FOUND | 요청한 리소스를 찾을 수 없습니다. |
| 405 | METHOD_NOT_ALLOWED | 지원하지 않는 요청 메서드입니다. |
| 406 | NOT_ACCEPTABLE | 지원하지 않는 응답 형식입니다. |
| 409 | DATA_CONFLICT | 요청이 현재 리소스 상태와 충돌합니다. |
| 415 | UNSUPPORTED_MEDIA_TYPE | 지원하지 않는 요청 형식입니다. |
| 500 | INTERNAL_SERVER_ERROR | 서버 내부 오류가 발생했습니다. |
| 429 | TOO_MANY_REQUESTS | 요청이 너무 많습니다. 잠시 후 다시 시도해 주세요. (`Retry-After` 헤더: 다시 보낼 수 있을 때까지의 초) |
| 503 | SERVICE_UNAVAILABLE | 현재 서비스를 이용할 수 없습니다. |
| 404 | USER_NOT_FOUND | 해당 사용자를 찾을 수 없습니다. |
| 기본 매핑 외 4xx | REQUEST_FAILED | 요청을 처리할 수 없습니다. |

`INVALID_REQUEST`, `UNAUTHORIZED`, `FORBIDDEN`, `USER_NOT_FOUND`, `INTERNAL_SERVER_ERROR`의 코드와 메시지는 기존 Notion 명세서의 문구를 그대로 사용합니다. 이벤트 내용 충돌은 이번 UTC 계약 변경에 따라 `DATA_CONFLICT`로 응답합니다. 사용자 재등록과 동일 이벤트 재전송은 오류가 아니라 200 성공 응답입니다.

User/Event MVC 및 MySQL 테스트에서 HTTP 상태·코드·메시지를 함께 검증하며, MVC 테스트는 예상하지 못한 예외가 내부 정보를 노출하지 않고 500 응답으로 변환되는지도 검증합니다.

## 조회 API 공통 규칙

기존 사용자 상세·등록·이벤트 수집 계약은 변경하지 않습니다. 다음 네 조회 API는 HTTP 200 / COMMON_200 및 기존 success/code/data/message 형식을 사용합니다. 조회로 AI 평가·Credit 산출 또는 데이터 변경을 수행하지 않습니다.

| 조건 | 규칙 |
|---|---|
| page | 0부터 시작, 기본 0, 음수 불가 |
| size | 기본 20, 1~100 |
| sort | 하나의 필드와 방향을 쉼표로 연결. 방향은 소문자 asc 또는 desc |

잘못된 정렬 필드·방향·형식, 숫자 형식·범위는 400 / INVALID_REQUEST입니다. page * size가 정수 offset 범위를 초과해도 400입니다. 동일한 정렬값은 ID를 같은 방향으로 추가 정렬합니다. 요청 사이 데이터가 추가되면 offset 페이지 위치는 바뀔 수 있습니다.

페이지 data 형식:

~~~json
{"content":[],"page":0,"size":20,"totalElements":0,"totalPages":0,"hasNext":false}
~~~

필터 결과 없음과 마지막 페이지 초과는 200 및 빈 content입니다. totalElements와 totalPages는 조건에 맞는 전체 결과를 나타냅니다.

## GET /api/v1/users

일반 서비스 키 전용입니다. 인증된 서비스만 조회하며 serviceId 선택은 허용하지 않습니다. 요청 조건은 page, size, sort입니다. 관리자 검색 필터를 지정하면 400입니다.

기본 정렬은 createdAt,desc 및 userId,desc이며 허용 필드는 createdAt, userId, creditScore입니다. content는 기존 UserResponse와 동일한 userId, serviceId, externalUserId, accountStatus, createdAt, creditScore, tier입니다. AI 평가·정책·이력 컬렉션은 포함하지 않습니다.

사용자·Credit은 DTO projection으로 함께 조회하며 사용자별 쿼리를 반복하지 않습니다. 반환할 페이지의 사용자에게 Credit이 없으면 기존 정합성 계약대로 500이며 자동 생성하지 않습니다.

예: GET /api/v1/users?page=0&size=20&sort=creditScore,desc

## GET /api/v1/users/{userId}/events

일반 서비스 키 전용입니다. userId 조건은 기존 상세와 같습니다. 사용자 미존재·타 서비스 사용자는 동일한 404 / USER_NOT_FOUND입니다. 소속 확인 후 사용자 및 서비스 조건으로 이벤트를 조회합니다.

| 조건 | 규칙 |
|---|---|
| page, size, sort | 공통 페이지 규칙 |
| eventType | 선택. BOOKING, CANCEL, CHECK_IN, BOOKING_ATTEMPT |
| from | 선택. 발생 시각 하한 포함 |
| to | 선택. 발생 시각 상한 미포함 |

기본 정렬은 occurredAt,desc 및 eventId,desc이며 허용 필드는 occurredAt, eventId입니다. 기간은 from <= occurredAt < to이며 둘 다 있으면 from < to여야 합니다. ISO 8601 오프셋이 필수이며 UTC로 정규화합니다. 정규화 후 1000~9999년·초 단위 정밀도를 요구합니다. 오프셋 누락·잘못된 날짜·0이 아닌 소수 초는 400입니다.

content는 기존 EventResponse와 동일합니다. eventId는 64비트 JSON 정수, occurredAt은 UTC Z 문자열이며 metadata 원형을 유지합니다. 과거 KST 데이터는 변환하지 않으므로 기존 명세의 시간 기준 확인이 필요합니다.

예: GET /api/v1/users/{userId}/events?eventType=BOOKING&from=2026-01-01T00:00:00Z&to=2026-02-01T00:00:00Z

양수 오프셋의 +는 URL에서 %2B로 인코딩합니다.

## 관리자 인증 및 데이터 범위

X-API-Key를 유지하며 별도 환경변수 BTS_ADMIN_API_KEYS를 설정합니다.

~~~json
[
  {"hash":"<64자리 SHA-256 해시>","allServices":false,"services":["ticket-service-a","ticket-service-b"]},
  {"hash":"<다른 64자리 SHA-256 해시>","allServices":true,"services":[]}
]
~~~

서비스 관리자는 allServices=false와 비어 있지 않은 services, 전체 관리자는 allServices=true와 빈 services를 사용합니다. 서비스 ID는 최대 50자이며 공백 문자열·앞뒤 공백은 불가합니다. 키 원문을 저장·반환·로그 출력하지 않습니다. 관리자 키 사이 및 기존 서비스 키와 같은 해시는 허용하지 않습니다. 잘못된 설정은 시작에 실패합니다. 미설정 또는 []이면 관리자 키를 인증하지 않습니다.

- 일반 서비스 키로 admin 경로 접근: 403 / FORBIDDEN.
- 관리자 키로 users 또는 events 접근: 403 / FORBIDDEN. 등록·수집용 서비스 키와 분리합니다.
- 키 누락·오류·복수 헤더: 401 / UNAUTHORIZED.
- serviceId 생략: 서비스 관리자는 허용 서비스 전체, 전체 관리자는 모든 서비스.
- serviceId 지정: 권한 내 해당 서비스만 조회. 권한 밖이면 403 / FORBIDDEN.
- 서비스 ID 권한은 대소문자·바이트를 구분하며 DB의 대소문자 무시 collation으로 범위가 확대되지 않습니다.

보호 경로는 /api/v1/admin 및 하위 경로입니다. 기존 서비스 키 환경변수와 동작을 유지합니다.

## GET /api/v1/admin/users

관리자 키 전용이며 content는 AdminUserResponse입니다. 기존 UserResponse의 모든 필드를 유지하고
anomalyScore(number/null), lastAssessedAt(LocalDateTime/null)를 추가합니다. 평가가 없으면 두 값은 null입니다.
최신 평가는 assessedAt 내림차순, 동률이면 assessmentId 내림차순으로 선택합니다.
기존 목록 쿼리와 페이지 내 사용자 전체의 최신 평가 일괄 조회를 사용하며 상세 API를 사용자별로 반복 호출하지 않습니다.

| 조건 | 규칙 |
|---|---|
| page, size, sort | 사용자 목록과 동일 |
| serviceId | 권한 범위 내 서비스 선택 |
| userId | 내부 ID 정확 검색, 1~50자 |
| externalUserId | 외부 ID 정확 검색, 1~100자 |
| accountStatus | ACTIVE 또는 SUSPENDED |
| tier | 저장된 등급 문자열 정확 검색, 1~20자 |
| minCreditScore, maxCreditScore | 각각 0~100, 최소 <= 최대 |
| createdFrom, createdTo | 기존 LocalDateTime 형식. 하한 포함·상한 미포함, from < to |

모든 조건은 AND로 결합하며 공백만 입력은 400입니다. 식별자·등급 검색은 기존 DB 문자열 비교 규칙을 유지하지만 서비스 권한 범위는 바이트 단위로 제한합니다. 새 등급 enum·AI 임계값·최신 정책 필터는 추가하지 않습니다.

예: GET /api/v1/admin/users?serviceId=ticket-service-a&accountStatus=ACTIVE&minCreditScore=70&sort=creditScore,desc

## GET /api/v1/admin/summary

관리자 대시보드 요약 통계입니다. #57에서 경로를 `/api/v1/dashboard/summary`에서 `/api/v1/admin/summary`로 바꿨습니다. 이전 경로는 제거되어 404입니다. 요청 조건, 응답 형식, 집계 방식은 그대로입니다.

관리자 키 전용입니다. 선택 조건은 serviceId(1~50자, 공백만 입력 불가)이며 권한 범위는 관리자 목록과 같습니다. 기간 조건 없는 누적 통계입니다.

data 예시:

~~~json
{
  "totalUsers":120,
  "activeUsers":110,
  "suspendedUsers":10,
  "usersWithCredit":120,
  "averageCreditScore":70.0,
  "usersByTier":{"BASE":120},
  "totalEvents":450,
  "eventsByType":{"BOOKING":300,"CANCEL":100,"CHECK_IN":50}
}
~~~

사용자 상태는 user_account 행, Credit은 user_credit의 현재 값, 이벤트는 behavior_event 행을 각각 집계하여 이력 JOIN에 의한 중복 계산을 방지합니다. 이벤트 수는 고유 예약 수가 아닙니다. 평균은 Credit이 있는 사용자만 대상으로 하며 대상이 없으면 null입니다. usersWithCredit으로 누락 여부를 확인할 수 있으며 누락 Credit을 생성하지 않습니다.

빈 범위는 건수 0, 평균 null, usersByTier 빈 객체입니다. BOOKING/CANCEL/CHECK_IN은 0이어도 반환하며 기존 데이터에 다른 유형이 있으면 해당 키도 포함합니다. 집계는 MySQL REPEATABLE_READ 트랜잭션의 동일 스냅샷에서 수행합니다.

이상 사용자 수는 임계값·최신 평가 기준의 별도 합의가 필요하여 포함하지 않습니다. 별도 테이블·Entity·스키마·인덱스 변경은 없습니다. 사용자 복합 정렬과 대시보드 대량 집계는 운영 데이터 규모에서 실행 계획 확인이 필요합니다.

등록 기간 조건은 MySQL DATETIME 범위인 1000~9999년을 사용합니다.

## 관리자 사용자 상세 및 이력 조회 (#35)

모든 경로는 기존 관리자 `X-API-Key`를 사용합니다. 일반 서비스 키는 403,
키 누락/오류는 401입니다. `userId`는 공백 불가, 최대 50자입니다.
존재하지 않는 사용자와 관리자 허용 서비스 범위 밖 사용자는 동일한 404 / USER_NOT_FOUND입니다.
전체 관리자는 모든 서비스의 사용자에 접근할 수 있습니다. 조회는 평가·정책 생성이나 Credit 갱신을 실행하지 않습니다.

### GET /api/v1/admin/users/{userId}

쿼리 파라미터는 없습니다. `data`는 `AdminUserDetailResponse`입니다.

```json
{
  "user": {
    "userId": "bts-user-uuid", "serviceId": "ticket-service-a", "externalUserId": "external-123",
    "accountStatus": "ACTIVE", "createdAt": "2026-11-01T10:00:00", "creditScore": 70, "tier": "BASE",
    "anomalyScore": 0.3, "lastAssessedAt": "2026-11-10T10:00:00", "latestAction": "ALLOW"
  },
  "latestPolicy": {
    "decisionId": 10, "userId": "bts-user-uuid", "context": "QUEUE_JOIN",
    "creditScore": 70, "anomalyScore": 0.3, "action": "ALLOW", "reason": "정상 사용자 판정",
    "decidedAt": "2026-11-10T10:01:00+09:00"
  }
}
```

`user`는 기존 UserDetailResponse와 동일합니다. `latestPolicy`는 기존 PolicyDecisionResponse이며
정책 생성 당시 점수의 스냅샷을 포함합니다. 정책이 없으면 null입니다.
최신 평가와 최신 정책은 독립적으로 선택되므로 서로 다른 평가를 참조할 수 있습니다.
현재 Credit 누락 시 기존 상세 계약과 동일하게 500입니다.
사용자·평가 시각은 기존 LocalDateTime, 정책 시각은 기존 KST 오프셋 형식을 유지합니다.

### GET /api/v1/admin/users/{userId}/events

`page,size,sort,eventType,from,to` 및 응답은 기존 일반 사용자 이벤트 조회와 동일합니다.
`eventType`은 BOOKING/CANCEL/CHECK_IN/BOOKING_ATTEMPT입니다.
기간은 UTC 정규화 후 `from <= occurredAt < to`이며, 오프셋이 필수입니다.
기본 정렬은 occurredAt,desc이고 occurredAt/eventId 정렬을 허용하며 ID로 동률 정렬합니다.
`data`는 `PageResponse<EventResponse>`입니다. 조건에 맞는 이력이 없으면 빈 content를 반환합니다.

### GET /api/v1/admin/users/{userId}/assessments

| 파라미터 | 규칙 |
|---|---|
| page | 0부터 시작, 기본 0 |
| size | 기본 20, 1~100 |
| sort | assessedAt / assessmentId / anomalyScore 중 하나와 asc / desc. 기본 assessedAt,desc |

동률은 assessmentId를 같은 방향으로 정렬합니다. 잘못된 정렬·페이지·offset 범위는 400 / INVALID_REQUEST입니다.
`data`는 `PageResponse<AssessmentResponse>`이며 예시는 다음과 같습니다.

```json
{
  "content": [{"assessmentId": 5, "anomalyScore": 0.3, "policyAction": "ALLOW",
    "modelVersion": "iforest-v1", "assessedAt": "2026-11-10T10:00:00"}],
  "page": 0, "size": 20, "totalElements": 1, "totalPages": 1, "hasNext": false
}
```

`anomalyScore`는 저장된 이상 탐지 점수를 그대로 반환합니다. DB에는 정상/이상 판정 라벨이 없으며 임의의 AI 판정 등급을 생성하지 않습니다.
`policyAction`은 **같은 사용자와 해당 평가에 연결된 최신 정책의 action**으로, AI 판정과 구분되는 정책 대응 결과입니다.
decidedAt 내림차순, 동률이면 decisionId 내림차순으로 선택하며 연결 정책이 없으면 null입니다.
이는 AI의 이진 판정값이 아니며 새 임계값을 적용하지 않습니다. 모델 판정 라벨이 필요하면 별도 계약 합의가 필요합니다.
이력이 없거나 마지막 페이지를 초과하면 200 및 빈 content를 반환합니다.

기존 일반 사용자 API의 DTO와 Demo Ticketing 계약은 변경하지 않습니다.
Credit 전용 두 API의 Bearer 형식 검사 및 서비스 범위 검증 누락은 이번 변경 대상에서 제외했으며 별도 보완이 필요합니다.

## 공연 정보 연동 및 관리자 조회 (#38)

공연 원본은 외부 티켓팅 서비스에 있습니다. BTS는 관리자 조회에 필요한 복제 정보만 저장하며 외부 DB에 연결하지 않습니다.
공연은 `(serviceId, concertId)`로 식별합니다. ID는 대소문자를 구분하며 concertId 및 관리자 serviceId는 공백 없이 1~50자입니다.
공연 시각은 오프셋을 포함한 ISO 8601로 입력하고 UTC `Z`로 반환합니다. UTC 기준 1000~9999년, 초 단위만 허용합니다.
DB에는 UTC DATETIME을 저장하며 클라이언트에서 화면 시간대로 변환합니다.

공통 응답은 `success/code/data/message`이며 성공은 200 / COMMON_200 / "요청이 성공했습니다."입니다.
아래 JSON은 공통 응답의 **data** 예시입니다. 전체 응답 예시는 다음과 같습니다.

```json
{"success":true,"code":"COMMON_200","data":{"serviceId":"ticket-service-a","concertId":"c1","name":"BTS Concert","startsAt":"2026-12-01T10:00:00Z","endsAt":"2026-12-01T12:00:00Z","venue":"Seoul Hall"},"message":"요청이 성공했습니다."}
```

### PUT /api/v1/concerts/{concertId} — 외부 공연 등록·갱신

#### 1. Header

| 이름 | 필수 | 설명 |
|---|---|---|
| X-API-Key | O | 일반 서비스 키 1개. 서비스 ID는 서버에서 결정 |
| Content-Type | O | application/json |

#### 2. Request

| 위치 | 필드 | 타입 | 필수 | 조건 |
|---|---|---|---|---|
| Path Variable | concertId | string | O | 외부 서비스 공연 ID, 공백 없이 1~50자 |
| Query String | 없음 | — | — | serviceId를 선택하는 기능 없음 |
| Body | name | string | O | 공백만 입력 불가, 최대 200자 |
| Body | startsAt | string(datetime) | O | 오프셋 필수, UTC 초 단위 |
| Body | endsAt | string(datetime) | O | startsAt보다 뒤, 동일 시각 불가 |
| Body | venue | string | O | 공백만 입력 불가, 최대 255자 |

```http
PUT /api/v1/concerts/c1
X-API-Key: <서비스 키>
Content-Type: application/json

{"name":"BTS Concert","startsAt":"2026-12-01T19:00:00+09:00","endsAt":"2026-12-01T21:00:00+09:00","venue":"Seoul Hall"}
```

#### 3. Response

신규·재전송·갱신 모두 200입니다. 동일 키는 원자적 upsert로 갱신하며 중복 행을 만들지 않습니다.
PATCH가 아닌 전체 기본정보 교체이며 name/시작/종료/장소를 매번 모두 전송합니다.

| data 필드 | 타입 | 의미 |
|---|---|---|
| serviceId | string | 인증된 서비스 ID |
| concertId | string | 외부 공연 ID |
| name | string | 공연명 |
| startsAt | string(datetime) | UTC 시작 시각 |
| endsAt | string(datetime) | UTC 종료 시각 |
| venue | string | 장소 |

```json
{"serviceId":"ticket-service-a","concertId":"c1","name":"BTS Concert","startsAt":"2026-12-01T10:00:00Z","endsAt":"2026-12-01T12:00:00Z","venue":"Seoul Hall"}
```

#### 4. Error

| HTTP | code | 원인 |
|---|---|---|
| 400 | INVALID_REQUEST | 필수 필드/길이/ID/시각/기간/JSON 오류 |
| 401 | UNAUTHORIZED | 키 누락·오류·복수 헤더 |
| 403 | FORBIDDEN | 관리자 키 사용 |
| 415 | UNSUPPORTED_MEDIA_TYPE | 지원하지 않는 요청 형식 |
| 500 | INTERNAL_SERVER_ERROR | DB 미적용 또는 처리되지 않은 내부 오류 |

#### 5. Exception

| 상황 | 처리 |
|---|---|
| 동일 공연 재전송·동시 등록 | 복합 UNIQUE 및 단일 upsert SQL로 보호. 중복 생성 없음 |
| 다른 서비스의 같은 concertId | 별도 공연으로 저장. 다른 서비스 행 변경 안 함 |
| 이벤트가 먼저 도착한 공연 | 등록 가능. 등록 후 기존 이벤트가 조회에 연결됨 |
| 공연 삭제·취소 상태 동기화 | 미구현. 별도 정책 합의 필요 |

### GET /api/v1/admin/concerts — 관리자 공연 목록

#### 1. Header

| 이름 | 필수 | 설명 |
|---|---|---|
| X-API-Key | O | 관리자 키 1개. 일반 서비스 키는 403 |

#### 2. Request

Path Variable과 Body는 없습니다.

| Query String | 타입 | 필수 | 기본값/조건 |
|---|---|---|---|
| serviceId | string | O | 관리자 권한 내 서비스, 공백 없이 1~50자 |
| page | integer | X | 0, 0 이상 |
| size | integer | X | 20, 1~100 |
| sort | string | X | startsAt,desc. startsAt / concertId / name 및 asc / desc |

`GET /api/v1/admin/concerts?serviceId=ticket-service-a&page=0&size=20&sort=startsAt,desc`

#### 3. Response

| data 필드 | 타입 | 설명 |
|---|---|---|
| content | ConcertResponse[] | 위 PUT 응답의 serviceId/concertId/name/startsAt/endsAt/venue |
| page, size | integer | 현재 페이지·크기 |
| totalElements, totalPages | integer | 전체 공연 수·전체 페이지 수 |
| hasNext | boolean | 다음 페이지 여부 |

```json
{"content":[{"serviceId":"ticket-service-a","concertId":"c1","name":"BTS Concert","startsAt":"2026-12-01T10:00:00Z","endsAt":"2026-12-01T12:00:00Z","venue":"Seoul Hall"}],"page":0,"size":20,"totalElements":1,"totalPages":1,"hasNext":false}
```

동률은 concertId를 같은 방향으로 정렬합니다. 목록에서는 이벤트 집계를 수행하지 않으며 통계는 상세에서 제공합니다.

#### 4. Error

| HTTP | code | 원인 |
|---|---|---|
| 400 | INVALID_REQUEST | serviceId 누락/형식, 페이지/offset/정렬 오류 |
| 401 | UNAUTHORIZED | 키 누락·오류·복수 헤더 |
| 403 | FORBIDDEN | 일반 서비스 키 또는 허용 범위 밖 serviceId |
| 500 | INTERNAL_SERVER_ERROR | DB 또는 내부 오류 |

#### 5. Exception

| 상황 | 처리 |
|---|---|
| 등록된 공연 없음·페이지 초과 | 200 및 빈 content |
| 이벤트만 있는 미등록 공연 | 목록 제외 |
| 전체 관리자 | 전체 관리자도 serviceId를 반드시 지정 |

### GET /api/v1/admin/concerts/{concertId} — 관리자 공연 상세

#### 1. Header

| 이름 | 필수 | 설명 |
|---|---|---|
| X-API-Key | O | 관리자 키 1개 |

#### 2. Request

| 위치 | 필드 | 타입 | 필수 | 조건 |
|---|---|---|---|---|
| Path Variable | concertId | string | O | 공백 없이 1~50자 |
| Query String | serviceId | string | O | 공백 없이 1~50자, AdminScope 범위 내 |
| Body | 없음 | — | — | — |

`GET /api/v1/admin/concerts/c1?serviceId=ticket-service-a`

#### 3. Response

| data 필드 | 타입 | 설명 |
|---|---|---|
| concert | ConcertResponse | 위 PUT 응답과 같은 공연 기본정보 |
| bookingAttemptCount | integer | STARTED/ENTERED가 있는 고유 (사용자, 시도, 공연) 그룹 수 |
| bookingAttemptUserCount | integer | 위 시작 이벤트가 있는 고유 사용자 수 |

```json
{"concert":{"serviceId":"ticket-service-a","concertId":"c1","name":"BTS Concert","startsAt":"2026-12-01T10:00:00Z","endsAt":"2026-12-01T12:00:00Z","venue":"Seoul Hall"},"bookingAttemptCount":5,"bookingAttemptUserCount":3}
```

#### 4. Error

| HTTP | code | 원인 |
|---|---|---|
| 400 | INVALID_REQUEST | serviceId 누락 또는 ID 형식 오류 |
| 401 | UNAUTHORIZED | 인증 실패 |
| 403 | FORBIDDEN | 일반 서비스 키 또는 권한 밖 서비스 |
| 404 | CONCERT_NOT_FOUND | 권한 내 서비스에 해당 공연이 미등록 |
| 500 | INTERNAL_SERVER_ERROR | DB 또는 내부 오류 |

#### 5. Exception

| 상황 | 처리 |
|---|---|
| 등록됐지만 이벤트 없음 | 200, 두 통계 모두 0 |
| 후속 단계만 있고 시작 없음 | 해당 시도·사용자 집계 제외 |
| 같은 시도의 여러 단계·중복 시작 | 시도는 1회. 같은 사용자의 여러 시도는 사용자 1명 |
| BOOKING/CANCEL/CHECK_IN | 이 통계에서 제외 |
| 다른 서비스 사용자에 잘못 연결된 이벤트 | 사용자 소속 서비스까지 검증하여 제외 |
| 공연별 AI 점수·이상 사용자 수 | 현재 평가에 공연 ID/판정 라벨이 없어 산출하지 않음 |

### GET /api/v1/admin/concerts/{concertId}/users — 공연별 사용자

#### 1. Header

| 이름 | 필수 | 설명 |
|---|---|---|
| X-API-Key | O | 관리자 키 1개 |

#### 2. Request

Path Variable concertId는 공백 없는 1~50자이며 Body는 없습니다.

| Query String | 타입 | 필수 | 조건 |
|---|---|---|---|
| serviceId | string | O | 공백 없는 1~50자, AdminScope 범위 내 |
| page, size, sort | integer, integer, string | X | 기존 관리자 사용자 목록과 동일. 기본 0/20/createdAt,desc; size 1~100 |
| userId, externalUserId | string | X | 정확 일치, 각각 1~50/1~100자 |
| accountStatus | string | X | ACTIVE 또는 SUSPENDED |
| tier | string | X | 정확 일치, 1~20자 |
| minCreditScore, maxCreditScore | integer | X | 0~100, 최소 <= 최대 |
| createdFrom, createdTo | string(datetime) | X | 사용자 등록일 필터. 기존 LocalDateTime, 하한 포함·상한 미포함 |

정렬은 createdAt/userId/creditScore 및 asc/desc를 지원하고 userId로 동률 정렬합니다.
모든 필터는 AND이며 공연 기간·사용자 활동 시각 필터와 최근 활동 기준 정렬은 제공하지 않습니다.

`GET /api/v1/admin/concerts/c1/users?serviceId=ticket-service-a&minCreditScore=70&sort=creditScore,desc`

#### 3. Response

| data 필드 | 타입 | 설명 |
|---|---|---|
| content | ConcertUserResponse[] | 중복 제거한 사용자 목록 |
| content[].user | AdminUserResponse | 기존 #35 관리자 사용자 DTO 재사용 |
| user.userId / serviceId / externalUserId | string | BTS ID / 서비스 ID / 외부 사용자 ID |
| user.accountStatus / tier | string | 계정 상태 / 현재 등급 |
| user.createdAt | string(datetime) | 기존 사용자 생성 LocalDateTime |
| user.creditScore | integer | user_credit의 현재 점수 |
| user.anomalyScore | number/null | **공연별 점수가 아닌 사용자의 최신 전체 평가 점수** |
| user.lastAssessedAt | string(datetime)/null | 최신 전체 평가의 기존 LocalDateTime |
| content[].lastBookingAttemptAt | string(datetime) | 해당 공연 BOOKING_ATTEMPT의 최대 occurred_at, UTC Z |
| page, size, totalElements, totalPages, hasNext | integer/boolean | 기존 PageResponse 구조 |

```json
{"content":[{"user":{"userId":"bts-uuid","serviceId":"ticket-service-a","externalUserId":"external-1","accountStatus":"ACTIVE","createdAt":"2026-11-01T10:00:00","creditScore":80,"tier":"BASE","anomalyScore":0.2,"lastAssessedAt":"2026-11-10T10:00:00"},"lastBookingAttemptAt":"2026-11-10T10:05:00Z"}],"page":0,"size":20,"totalElements":1,"totalPages":1,"hasNext":false}
```

#### 4. Error

| HTTP | code | 원인 |
|---|---|---|
| 400 | INVALID_REQUEST | serviceId 누락, ID/페이지/정렬/검색조건 오류 |
| 401 | UNAUTHORIZED | 인증 실패 |
| 403 | FORBIDDEN | 일반 서비스 키 또는 권한 밖 서비스 |
| 404 | CONCERT_NOT_FOUND | 미등록 공연 |
| 500 | INTERNAL_SERVER_ERROR | 현재 Credit 누락(기존 목록 정합성 계약) 또는 DB/내부 오류 |

#### 5. Exception

| 상황 | 처리 |
|---|---|
| 같은 사용자 여러 시도·여러 이벤트 | DB의 EXISTS 조건으로 사용자 행 중복 방지 |
| 시작 없는 사용자 | 제외 |
| 평가 없음 | anomalyScore/lastAssessedAt null |
| 조회 결과 없음·페이지 초과 | 200 및 빈 content |
| 최근 활동 | 포함된 사용자의 해당 공연 모든 BOOKING_ATTEMPT 중 최대 발생 시각. sequence 최신 상태와 다른 개념 |
| AI·Credit·정책 | 조회만 수행. 계산·평가·정책 생성을 호출하지 않음 |

### 공통 처리 및 배포 주의

- 모든 관리자 조회는 serviceId 필수이며 AdminScope로 검증합니다. 범위 밖 serviceId는 403입니다.
- 서비스·공연 ID 비교는 바이트 기준으로 제한하여 다른 서비스/대소문자 변형이 혼입되지 않도록 합니다.
- 이벤트 수집은 공연 등록 여부를 검사하지 않습니다. 미등록 공연 이벤트도 수집하고 등록 후 기존 이벤트를 연결합니다.
- 조회는 MySQL REPEATABLE_READ 읽기 트랜잭션으로 처리하며 페이지 내 최신 평가·활동은 일괄 조회합니다.
- 오류 메시지는 INVALID_REQUEST="요청 데이터가 올바르지 않습니다.", UNAUTHORIZED="인증이 필요합니다.",
  FORBIDDEN="접근 권한이 없습니다.", CONCERT_NOT_FOUND="해당 공연을 찾을 수 없습니다.",
  INTERNAL_SERVER_ERROR="서버 내부 오류가 발생했습니다."입니다. MVC의 405/406/415도 기존 공통 규칙을 따릅니다.
- 신규 빈 DB는 schema.sql, 기존 DB는 `db/manual/038-create-concert.sql`, `db/manual/040-behavior-event-occurred-at-millis.sql`, `db/manual/056-booking-history-attendance.sql`을 순서대로 검토 후 수동 적용합니다.
- Demo Ticketing 연동 방법은 [공연 정보 연동 가이드](concert-integration.md)를 참고합니다.

## 관람 이력 및 Credit 연동 (#56)

`POST /api/v1/events`로 수집한 BOOKING / CANCEL / CHECK_IN 이벤트를 티켓 단위 관람 이력(`booking_history`)에 반영하고, 관람 결과가 바뀌면 Credit을 다시 계산합니다. 이벤트 요청·응답 형식은 바뀌지 않았습니다.

### 이벤트 → 관람 이력

이벤트 저장과 이력 갱신, Credit 갱신은 한 트랜잭션입니다. 하나라도 실패하면 이벤트도 저장되지 않으며 외부 서비스가 재전송하면 다시 처리됩니다. 새로 저장된 이벤트만 반영하고, 같은 이벤트의 재전송(HTTP 200)은 아무것도 바꾸지 않습니다.

| 이벤트 | 사용하는 값 | 처리 |
|---|---|---|
| BOOKING | `bookingId`, `metadata.ticketIds`, `metadata.concertId`, `metadata.performanceStartsAt`, `metadata.performanceEndsAt` | 티켓마다 `BOOKED` 행을 만듭니다. 이미 행이 있는 티켓은 예매 정보만 채우고 상태를 바꾸지 않습니다. |
| CANCEL | `bookingId`, `metadata.ticketIds` | `BOOKED` → `CANCELLED`. `COMPLETED`는 유지합니다. `NO_SHOW`는 `CANCELLED`로 정정합니다(취소가 늦게 전달된 경우). `ticketIds`가 없으면 같은 예매의 모든 티켓이 대상입니다. |
| CHECK_IN | `ticketId`, `bookingId`, 공연 metadata | `BOOKED` → `COMPLETED`. `NO_SHOW`는 `COMPLETED`로 정정합니다. BOOKING보다 먼저 도착하면 `COMPLETED` 행을 새로 만듭니다. `CANCELLED` / `AUTO_CANCELLED` 티켓은 바꾸지 않습니다. |

- 티켓은 `(service_id, ticket_id)`로 식별하며 DB UNIQUE 제약으로 중복 행을 막습니다.
- 이벤트 ID만 다른 같은 티켓의 CHECK_IN은 이벤트로는 저장되지만 이력과 Credit은 바뀌지 않습니다.
- `metadata.ticketIds`가 없는 BOOKING, 공연 시작 시각을 알 수 없는 BOOKING은 이벤트만 저장하고 이력을 만들지 않습니다. 공연 시각이 metadata에 없으면 등록된 공연 정보(`concert`)를 씁니다.
- 다른 사용자의 티켓으로 이미 기록된 `ticketId`가 오면 이력을 바꾸지 않고 경고 로그만 남깁니다.

### NO_SHOW 판정

주기 작업이 `BOOKED` 상태이고 `공연 종료 시각 + 유예 시간`이 지난 티켓을 `NO_SHOW`로 바꿉니다. CHECK_IN이 없다는 이유만으로 즉시 판정하지 않습니다.

| 설정 (환경변수) | 기본값 | 설명 |
|---|---|---|
| `bts.no-show.enabled` (`NO_SHOW_ENABLED`) | `true` | 주기 작업 사용 여부 |
| `bts.no-show.grace` (`NO_SHOW_GRACE`) | `PT1H` | 공연 종료 후 유예 시간. CHECK_IN이 비동기로 전송·재시도되므로 0으로 두지 않습니다. |
| `bts.no-show.check-interval-ms` (`NO_SHOW_CHECK_INTERVAL_MS`) | `60000` | 확인 주기 |

- 종료 시각은 BOOKING의 `performanceEndsAt`(예매 당시 값)입니다. 종료 시각이 없는 행은 판정하지 않습니다.
- 공연 일정이 예매 이후 뒤로 바뀌어 등록된 공연의 종료 시각이 더 늦으면, 이력의 공연 시각을 그 값으로 맞추고 새 종료 시각 기준으로 판정합니다. 앞당겨진 경우에는 예매 당시 종료 시각을 그대로 써서 판정이 빨라지지 않게 합니다.
- `COMPLETED`, `CANCELLED`, `AUTO_CANCELLED`는 대상이 아닙니다. 조건에 `status = BOOKED`가 있어 같은 티켓을 두 번 판정하지 않습니다.
- 판정 뒤에 도착한 CHECK_IN은 `NO_SHOW`를 `COMPLETED`로 정정합니다.

### Credit 반영

계산식과 가중치는 그대로입니다: `BaseCredit = 100 × (A + 5) / (A + 2N + 1.5C + 10)`, `Credit = round(max(0, min(100, BaseCredit − DynamicPenalty)))`. A, N, C는 `booking_history`의 `COMPLETED`, `NO_SHOW`, `AUTO_CANCELLED` **티켓 수**입니다.

- 수동 평가(`POST /api/v1/users/{userId}/credit/evaluate`)는 적용한 DynamicPenalty(AI + Rule)를 `user_credit.dynamic_penalty`에 저장합니다. 응답과 계산 결과는 이전과 같습니다.
- 관람 이력 자동 갱신은 감점을 새로 계산하지 않고 저장된 DynamicPenalty를 그대로 적용합니다. 따라서 같은 관람 이력과 같은 감점이면 수동 평가와 자동 갱신의 결과가 같습니다.
- Credit이 다시 계산되는 전환은 `→ COMPLETED`, `BOOKED → NO_SHOW`, `NO_SHOW → COMPLETED / CANCELLED`입니다. `BOOKED` 생성과 `BOOKED → CANCELLED`는 A, N, C가 바뀌지 않으므로 계산하지 않습니다.
- `credit_history`는 상태가 실제로 바뀐 경우에만 남습니다. 이벤트로 인한 변경은 `event_id`에 해당 이벤트가 연결되고, NO_SHOW 판정은 `event_id`가 NULL입니다. 한 사용자의 티켓 여러 장이 한 번의 판정에서 함께 NO_SHOW가 되면 한 건으로 기록합니다.
- 감점 정보가 저장되지 않은 기존 사용자(`dynamic_penalty`가 NULL):
  - 평가 이력(`credit_history`)이 없으면 감점을 받은 적이 없으므로 감점 0으로 계산합니다.
  - 평가 이력이 있으면 당시 감점을 알 수 없으므로 점수를 역산하지 않고 그대로 둡니다. 관람 이력은 계속 쌓이고, 다음 수동 평가가 감점을 저장하면서 그 이력을 반영합니다.

### GET /api/v1/users/{userId}/bookings

사용자의 티켓별 관람 이력을 조회합니다. 서비스 API Key(`X-API-Key`)가 필요하며 해당 서비스의 사용자만 조회할 수 있습니다. 다른 서비스의 사용자는 404 / `USER_NOT_FOUND`입니다.

| Query | 설명 |
|---|---|
| `page`, `size` | 조회 API 공통 규칙과 같습니다(기본 0 / 20, 최대 100). |
| `sort` | `performanceStartsAt`(기본, desc), `bookedAt`, `historyId` 중 하나와 `asc` / `desc` |
| `status` | `BOOKED`, `COMPLETED`, `NO_SHOW`, `AUTO_CANCELLED`, `CANCELLED` 중 하나. 그 외 값은 400입니다. |

```json
{
  "success": true,
  "code": "COMMON_200",
  "message": "요청이 성공했습니다.",
  "data": {
    "content": [
      {
        "historyId": 12,
        "serviceId": "ticket-service-a",
        "bookingId": "b_0d6a…",
        "ticketId": "t_91c2…",
        "concertId": "c1",
        "concertName": "테스트 공연",
        "venue": "테스트 홀",
        "status": "COMPLETED",
        "bookedAt": "2026-10-01T09:00:00Z",
        "performanceStartsAt": "2026-10-10T10:00:00Z",
        "performanceEndsAt": "2026-10-10T12:00:00Z",
        "createdAt": "2026-10-01T09:00:01Z"
      }
    ],
    "page": 0, "size": 20, "totalElements": 1, "totalPages": 1, "hasNext": false
  }
}
```

- 시각은 모두 UTC입니다. `performanceStartsAt` / `performanceEndsAt`은 이력에 저장된 값이고, `concertName` / `venue`는 등록된 공연 정보가 있을 때만 채워지며 없으면 `null`입니다.
- #56 이전에 적재된 행은 `serviceId`, `ticketId`, `performanceEndsAt`이 `null`입니다.

### GET /api/v1/admin/users/{userId}/bookings

관리자 API Key가 필요합니다. Query와 응답은 위와 같고, 관리자 키의 서비스 범위를 벗어난 사용자는 404 / `USER_NOT_FOUND`입니다. 서비스 키로 호출하면 403입니다.

### DB 변경과 적용

기존 DB에는 `backend/db/manual/056-booking-history-attendance.sql`을 검토 후 한 번 수동 적용합니다. 애플리케이션은 스키마를 자동으로 바꾸지 않으며, 적용 전에 새 버전을 띄우면 `booking_history` / `user_credit` 조회·저장이 실패합니다.

- `booking_history`: `service_id`, `ticket_id`, `event_ends_at` 추가, `booking_reference`를 100자로 확장, `UNIQUE (service_id, ticket_id)`와 `(status, event_ends_at)` 인덱스 추가, 상태 `BOOKED` 추가.
- `user_credit`: `credit_score` 기본값 70 → 50, `dynamic_penalty` 추가.
- 기존 행은 삭제·수정하지 않습니다. 기존 사용자의 점수(70 포함)는 그대로 남습니다.
- 이미 적용한 DB에서 다시 실행하면 첫 문장이 `Duplicate column name 'service_id'`로 실패하고 아무것도 바뀌지 않습니다.

## Credit 감점 및 위험 정책 기준 (#60)

AI 모델 `fds-if-v4.0.0`부터 `anomalyScore`는 **탐지 임계값을 0.5에 맞춘 값**입니다(0.5 이상이 이상 판정). 이에 맞춰 AI 감점식과 CAPTCHA 기준을 바꿨습니다. API의 요청·응답 형식, DB 스키마, 나머지 기준은 그대로입니다. 변경 근거와 시뮬레이션은 [issue60-credit-risk-policy/REPORT.md](issue60-credit-risk-policy/REPORT.md)에 있습니다.

### Credit 계산식 (`POST /api/v1/users/{userId}/credit/evaluate`)

```
BaseCredit     = 100 × (A + 5) / (A + 2N + 1.5C + 10)                 변경 없음
AI 감점        = 40 × max(0, 2 × anomalyScore − 1)                     변경 (이전: 40 × anomalyScore)
Rule 감점      = min(30, 카드 + IP + 분산)                              변경 없음
DynamicPenalty = min(70, AI 감점 + Rule 감점)                           변경 없음
Credit         = round(max(0, min(100, BaseCredit − DynamicPenalty)))   변경 없음
```

| 항목 | 기준 |
|---|---|
| AI 감점 | `anomalyScore`를 0~1로 제한한 뒤 계산합니다. 0.5 이하는 0점, 0.75는 20점, 1.0은 40점입니다. 최신 평가가 없으면(null) 0점입니다 |
| 카드 공유 | `user_card`의 같은 카드 해시를 가진 고유 계정 수의 최댓값. 2~3계정 5점, 4계정 이상 15점. `BOOKING` 이벤트의 `metadata.paymentIdentifier`(가명화 시 토큰)가 `SHA-256("{serviceId 바이트 수}:{serviceId}:{결제 식별자}")`로 `user_card`에 기록된다(#63) |
| IP 집중도 | `recentIpAttemptCount`(최근 10분 같은 IP의 고유 예매 시도 수)가 5 이상이면 5점. 수동 평가는 요청 값을, AI 평가 반영은 `BOOKING_ATTEMPT` 이벤트의 `metadata.ipAddress`로 센 값을 쓴다. IP가 없으면 감점하지 않는다(#63) |
| 요청 간격 분산 | 요청의 `intervalVariance`가 null이 아니고 1.0 미만이면 5점. **null이면 감점하지 않습니다** |
| 등급 | 40 이상 `NORMAL`, 20~39 `SUSPICIOUS`, 19 이하 `HIGH_RISK` |

`intervalVariance`에는 Feature 정의 v2의 `bookingIntervalVariance`(유효한 예매 간격이 5개 미만이면 null)를 넘겨야 합니다. null을 0으로 바꿔 넘기면 감점됩니다.

이미 저장된 `user_credit.dynamic_penalty`는 다시 계산하지 않습니다. 이전 식으로 저장된 감점은 다음 평가(`/credit/evaluate`) 때 새 식으로 바뀝니다.

### 위험 정책 (`PolicyDecisionService`)

위에서부터 먼저 맞는 조건을 적용합니다.

| 순서 | 조건 | action |
|---|---|---|
| 0 | 최신 RiskAssessment 없음 | Credit 40 이상 `ALLOW`, 20~39 `REQUIRE_CAPTCHA`, 19 이하 `DELAY` |
| 1 | Credit < 20 그리고 anomalyScore ≥ 0.85 | `RESTRICT` |
| 2 | Credit < 20 또는 anomalyScore ≥ 0.70 | `DELAY` |
| 3 | Credit < 40 또는 anomalyScore ≥ **0.50** | `REQUIRE_CAPTCHA` (이전: 0.40) |
| 4 | 그 외 | `ALLOW` |

### POST /api/v1/users/{userId}/policy-decisions

외부 서비스가 제재를 적용할 지점에서 호출합니다. 서비스 키 `X-API-Key`가 필요합니다. 호출할 때마다 `policy_decision` 행이 새로 생기며 멱등 키는 없습니다.

| 필드 | 조건 |
| --- | --- |
| context | 필수. 앞뒤 공백을 뗀 값이 `QUEUE_JOIN` 또는 `BOOKING_ATTEMPT`. 판정 기준은 두 값이 같고 기록에만 쓰임 |
| concertId | 선택, 최대 50자. 없거나 공백이면 공연 정보 없이 기록 |

성공은 HTTP 201 / `COMMON_201`이며 message는 "대응 정책이 결정되었습니다."입니다.

```json
{
  "success": true,
  "code": "COMMON_201",
  "data": {
    "decisionId": 123,
    "userId": "c4825ba5-5692-44eb-9882-a8abf733008e",
    "context": "QUEUE_JOIN",
    "creditScore": 31,
    "anomalyScore": 0.68,
    "action": "REQUIRE_CAPTCHA",
    "reason": "의심 사용자 판정: 추가 인증을 통한 자동화 여부 검증",
    "decidedAt": "2026-11-24T05:01:00Z",
    "concertId": "c1"
  },
  "message": "대응 정책이 결정되었습니다."
}
```

`creditScore`와 `anomalyScore`는 결정 당시의 값입니다. AI 평가가 없으면 `anomalyScore`는 null입니다. `action`은 `ALLOW`, `REQUIRE_CAPTCHA`, `DELAY`, `RESTRICT` 중 하나입니다.

| 상황 | HTTP / code |
| --- | --- |
| context 누락·공백, concertId 50자 초과, JSON 오류 | 400 / INVALID_REQUEST |
| context가 허용 값이 아님 | 400 / INVALID_CONTEXT |
| 키 누락·인증 실패 | 401 / UNAUTHORIZED |
| 관리자 키 사용 | 403 / FORBIDDEN |
| 사용자 없음, 다른 서비스의 사용자 | 404 / USER_NOT_FOUND |
| 사용자에게 Credit 행이 없음 | 404 / CREDIT_NOT_FOUND |

다른 서비스의 사용자는 다른 사용자 API와 같이 404 / `USER_NOT_FOUND`로 숨깁니다(UUID 존재 여부를 드러내지 않음). 이전에는 403이었습니다.

`anomalyScore`는 매크로일 확률이 아니며, 모델 버전이 다르면 값의 눈금이 다릅니다. 현재 정책과 Credit 계산은 `model_version`을 구분하지 않고 최신 평가를 읽습니다. AI 연동 시 처리해야 할 사항은 위 보고서의 "후속 연동 확인 사항"에 정리했습니다.

## 관리자 조회 API 개선 및 저장 구조 (#67)

AI 평가, Credit, 위험 정책은 서로 다른 개념이며 응답에서 필드를 나눠 제공합니다.

| 개념 | 필드 | 의미 |
|---|---|---|
| AI 이상탐지 | `anomalyScore`, `anomalyUsers` 등 | 가장 최근에 **성공한** AI 평가의 점수. 0.5 이상이 탐지. 평가가 없으면 null(0이 아님) |
| 평가 상태 | `assessmentStatus` | 가장 최근 평가 **시도**의 상태: `OK`, `INSUFFICIENT_DATA`, `INVALID`, `NOT_EVALUATED` |
| Credit 등급 | `tier` | Credit 점수 구간. AI 이상탐지나 정책과 별개 |
| 예상 정책 | `expectedPolicy`, `usersByExpectedPolicy` | 현재 Credit과 최신 점수로 지금 요청하면 받을 조치. 조회용 계산이며 기록을 만들지 않음 |
| 정책 결정 | `latestPolicy` | 외부 서비스의 요청으로 실제 내려진 결정(`policy_decision`) |
| 실제 제재 | `sanctions` | 외부 서비스가 실제로 적용했다고 보고한 정책(`policy_application`) |

관리자 조회 API는 모두 읽기 전용입니다. Credit, 평가, 정책 결정을 만들거나 바꾸지 않습니다.
인증과 서비스 범위는 기존과 같습니다(관리자 키, `AdminScope`. 범위 밖 사용자는 404, 범위 밖 `serviceId`는 403).

### 시각 표기

- #67에서 추가한 응답 필드와 신규 API의 시각은 UTC이며 `Z`가 붙습니다.
- `GET /api/v1/users/{userId}/credit`의 `updatedAt`, `/credit-history`의 `createdAt`, 정책 결정 응답의 `decidedAt`은
  이전에 UTC 값을 변환 없이 `+09:00`으로 표기했습니다. 이제 `Z`로 표기합니다. **같은 문자열을 KST로 해석하던 호출자는
  값이 9시간 달라 보이므로 확인이 필요합니다**(실제 시각이 바뀐 것이 아니라 표기가 맞게 바뀐 것입니다).
- 기존 관리자 API의 오프셋 없는 시각(`createdAt`, `lastAssessedAt`, `assessedAt`, `calculatedAt`)은 호환성을 위해 그대로 둡니다. 값은 UTC입니다.

### 기존 Credit API 인증 변경

`GET /api/v1/users/{userId}/credit`, `GET /api/v1/users/{userId}/credit-history`

- 이전: API 키 필터를 거치지 않고 `Authorization: Bearer <아무 값>`이면 통과했습니다. 서비스 범위 검사도 없었습니다.
- 이후: 다른 사용자 API와 같이 **서비스 키 `X-API-Key`**로 인증하고, 그 서비스에 속한 사용자만 조회합니다.

| 요청 | 응답 |
|---|---|
| `X-API-Key` 없음(Bearer만 있음), 잘못된 키 | 401 `UNAUTHORIZED` |
| 다른 서비스의 사용자 | 404 `USER_NOT_FOUND` |
| 관리자 키 | 403 `FORBIDDEN` (관리자는 아래 관리자용 API 사용) |

`Authorization: Bearer`로 호출하던 클라이언트는 `X-API-Key`로 바꿔야 합니다. ticket-fds-demo-ticketing과 관리자 프런트엔드는 이 두 API를 호출하지 않습니다.

### Credit 재평가 API 서비스 범위 검증 (#64)

`POST /api/v1/users/{userId}/credit/evaluate`

- 이전: 서비스 키로 인증은 했지만 사용자의 소속 서비스는 확인하지 않아, **다른 서비스 사용자의 Credit도 다시 계산해 바꿀 수 있었습니다.**
- 이후: 인증된 서비스에 속한 사용자만 재평가합니다. 다른 서비스 사용자면 아무것도 바꾸지 않습니다.
  소속 확인은 사용자 행을 잠근 직후, Credit을 읽거나 쓰기 전에 합니다.

| 요청 | 응답 |
|---|---|
| `X-API-Key` 없음, 잘못된 키 | 401 `UNAUTHORIZED` |
| 다른 서비스의 사용자 | 404 `USER_NOT_FOUND` (없는 사용자와 같은 응답이라 다른 서비스 사용자의 존재 여부가 드러나지 않습니다) |
| 관리자 키 | 403 `FORBIDDEN` |

요청·응답 형식과 계산식은 그대로입니다. BTS 내부의 자동 갱신(AI 평가 반영, 관람 이력 반영)은 이 API를 거치지 않으므로 영향이 없습니다.

### GET /api/v1/admin/users/{userId}/credit-history (신규)

Credit 변경 이력과 산출 근거. 파라미터는 `page`(기본 0), `size`(기본 20, 최대 100), `startDate`, `endDate`(UTC 날짜 `yyyy-MM-dd`, 둘 다 그날 포함)입니다. 최신순입니다.

```json
{"content":[{"historyId":73,"eventId":null,"scoreBefore":50,"scoreAfter":20,"reason":"AI 이상도 평가 반영",
  "createdAt":"2026-11-24T13:07:12Z",
  "calculation":{"calculationId":41,"historyId":73,"kind":"EVALUATION","assessmentId":88,"sourceCalculationId":null,
    "completedCount":0,"noShowCount":0,"autoCancelledCount":0,
    "anomalyScore":0.75,"recentIpAttemptCount":5,"intervalVariance":0.5,"cardSharedAccounts":0,
    "baseCredit":50.0,"aiPenalty":20.0,"cardPenalty":0.0,"ipPenalty":5.0,"variancePenalty":5.0,
    "rulePenaltyRaw":10.0,"rulePenalty":10.0,"dynamicPenalty":30.0,"rawCredit":20.0,
    "scoreBefore":50,"scoreAfter":20,"tier":"SUSPICIOUS","reason":"AI 이상도 평가 반영","createdAt":"2026-11-24T13:07:12Z"}}],
 "page":0,"size":20,"totalElements":1,"totalPages":1,"hasNext":false}
```

- `calculation`은 그 변경을 만든 **저장된** 산출 근거입니다. #67 이전 이력은 `null`이며 다시 계산해 채우지 않습니다.
- 읽는 법: `baseCredit - dynamicPenalty = rawCredit` → 0~100으로 제한하고 반올림 → `scoreAfter`.
  `dynamicPenalty = min(70, aiPenalty + rulePenalty)`, `rulePenalty = min(30, rulePenaltyRaw)`,
  `rulePenaltyRaw = cardPenalty + ipPenalty + variancePenalty`.
- `kind`가 `ATTENDANCE`(관람 이력 변경)이면 감점을 새로 계산하지 않고 저장된 `dynamicPenalty`를 재사용한 것입니다.
  감점 상세와 룰 입력값은 `null`이고, 그 감점을 계산한 평가는 `sourceCalculationId`가 가리킵니다(#67 이전 감점이면 `null`).
- Credit을 계산할 때마다 산출 근거가 1건 생깁니다. 점수가 그대로여도 생깁니다.

### GET /api/v1/admin/users/{userId}/assessment-attempts (신규)

AI 평가 시도 이력. 성공한 평가뿐 아니라 데이터 부족 · INVALID로 끝난 시도도 최신순으로 돌려줍니다. `page`, `size`, `sort`(`attemptId,asc|desc`).

```json
{"content":[
  {"attemptId":12,"status":"INSUFFICIENT_DATA","reason":"AI가 데이터 부족으로 판정하지 않았습니다 (bookingCount=0).",
   "modelVersion":"fds-if-v4.0.0","calculatedAt":"2026-11-24T05:01:00Z","createdAt":"2026-11-24T05:01:01Z",
   "assessmentId":null,"anomalyScore":null,
   "features":{"bookingCount":0,"avgBookingInterval":null,"bookingIntervalVariance":null,"cancelRate":null,"cardReuseCount":1,"ipBookingDensity":1}},
  {"attemptId":11,"status":"OK","reason":null,"modelVersion":"fds-if-v4.0.0","calculatedAt":"2026-11-24T05:00:00Z",
   "createdAt":"2026-11-24T05:00:01Z","assessmentId":88,"anomalyScore":0.75,
   "features":{"bookingCount":2,"avgBookingInterval":30.0,"bookingIntervalVariance":null,"cancelRate":null,"cardReuseCount":1,"ipBookingDensity":1}}],
 "page":0,"size":20,"totalElements":2,"totalPages":1,"hasNext":false}
```

- `OK`가 아니면 `anomalyScore`와 `assessmentId`는 `null`입니다. 평가 불가를 0점이나 정상으로 바꾸지 않습니다.
- `features`는 그 시도에서 **AI에 실제로 보낸 값**입니다. 결측값은 `null`입니다.
- AI 서버 장애 · 타임아웃은 평가 상태가 아니므로 기록하지 않습니다(다음 주기에 재시도).
- #67 이전에 평가된 사용자는 시도 이력이 없습니다. 이때 성공한 평가가 있으면 상태는 `OK`로 봅니다.

### GET /api/v1/admin/users/{userId}/assessments (확장)

각 평가에 `features`(평가 당시 AI에 보낸 Feature 6개)가 추가됐습니다. #67 이전 평가는 `features: null`입니다.
`GET /api/v1/admin/users/{userId}/features`는 지금까지와 같이 **조회 시점**에 계산한 값을 돌려줍니다.

### GET /api/v1/admin/users, /api/v1/admin/concerts/{concertId}/users (확장)

추가 파라미터:

| 파라미터 | 설명 |
|---|---|
| `sort=anomalyScore,asc\|desc` | 최신 이상 점수 정렬. 미평가 사용자는 방향과 관계없이 뒤에 옵니다 |
| `minAnomalyScore`, `maxAnomalyScore` | 0~1. 미평가 사용자는 범위 조건에서 빠집니다(0으로 보지 않음). min > max면 400 |
| `assessed=true\|false` | 성공한 평가가 있는 / 없는 사용자 |
| `keyword` | `userId` 또는 `externalUserId` 부분 일치. `%`, `_`는 문자 그대로 찾습니다 |

각 사용자에 `assessmentStatus`가 추가됐습니다. 검색 · 정렬 · 페이지 계산은 모두 DB에서 합니다.
`tier`, `minCreditScore`, `maxCreditScore` 등 기존 파라미터는 그대로입니다.

### GET /api/v1/admin/users/{userId} (확장)

기존 `user`, `latestPolicy`에 다음이 추가됐습니다.

```json
{"user":{"...":"..."},"latestPolicy":null,
 "assessmentStatus":"INVALID",
 "latestAttempt":{"attemptId":13,"status":"INVALID","reason":"features.bookingCount는 null일 수 없습니다.","...":"..."},
 "expectedPolicy":"DELAY","dynamicPenalty":20.0,
 "latestCalculation":{"kind":"EVALUATION","aiPenalty":20.0,"...":"..."}}
```

`user.anomalyScore`는 최신 **성공** 평가의 점수이고 `assessmentStatus`는 최신 **시도**의 상태입니다. 둘은 다를 수 있습니다.

### GET /api/v1/admin/summary (확장)

추가 필드(모두 고유 사용자 수):

| 필드 | 정의 |
|---|---|
| `assessedUsers`, `unassessedUsers` | 성공한 AI 평가가 있는 / 없는 사용자 |
| `anomalyUsers` | 최신 이상 점수가 0.5 이상인 사용자. 미평가 사용자는 넣지 않음 |
| `insufficientDataUsers` | 가장 최근 평가 시도가 `INSUFFICIENT_DATA`인 사용자 |
| `usersByTierRatio` | Credit 등급별 비율(0~1) |
| `usersByExpectedPolicy` | 예상 조치별 사용자 수(`ALLOW`, `REQUIRE_CAPTCHA`, `DELAY`, `RESTRICT`) |
| `expectedSanctionUsers` | 그중 `ALLOW`가 아닌 사용자 수 |
| `sanctions` | 실제 제재 적용 통계(아래) |

### sanctions — 실제 제재 적용 통계

```json
{"recorded":true,"appliedUserCount":2,
 "byPolicy":{"REQUIRE_CAPTCHA":{"userCount":2,"applicationCount":3},
             "DELAY":{"userCount":0,"applicationCount":0},"RESTRICT":{"userCount":0,"applicationCount":0}},
 "captcha":{"challenged":3,"passed":1,"failed":1}}
```

| 필드 | 집계 기준 |
|---|---|
| `recorded` | 그 서비스가 정책 적용 기록을 한 번이라도 보냈는지. `false`면 "제재 없음"이 아니라 "기록 없음"이고 나머지는 `null` |
| `appliedUserCount` | 제재가 실제로 적용된 **고유 사용자** 수. 정책별 사용자 수의 합이 아님 |
| `byPolicy.*.userCount` | 그 정책이 적용된 고유 사용자 수 |
| `byPolicy.*.applicationCount` | 그 정책의 적용 횟수 = **고유 정책 결정** 수. CAPTCHA 요구와 그 통과 · 실패 기록은 같은 결정이므로 1회 |
| `captcha` | CAPTCHA 인증 결과(고유 결정 수). 제재 적용 횟수와 별개의 통계 |

연동 전 서비스와 #67 이전 기간은 기록이 없습니다. 과거 제재 인원을 추정하지 않습니다.

### GET /api/v1/admin/concerts (확장)

- `name`: 공연 이름 부분 검색(대소문자 구분 없음). DB에서 걸러 `totalElements`에 반영됩니다.
- 각 공연에 `anomalyUserCount`가 추가됐습니다.
- `includeStatistics`(boolean, 기본값 `true`): `false`면 이벤트 집계를 건너뛰고 공연 기본 정보만 돌려줍니다. 이때 `anomalyUserCount`는 `null`입니다(0명과 다름). 관리자 화면은 `false`로 먼저 받아 공연명·일시를 그리고, 집계가 포함된 응답을 뒤이어 받습니다.

### GET /api/v1/admin/concerts/{concertId} (확장)

기존 `concert`, `bookingAttemptCount`, `bookingAttemptUserCount`에 다음이 추가됐습니다. **세는 단위가 다릅니다.**

| 필드 | 단위 | 정의 |
|---|---|---|
| `bookingSuccessCount` | 고유 시도 | 마지막 단계 · 상태가 `COMPLETED/SUCCEEDED` |
| `bookingFailureCount` | 고유 시도 | 마지막 상태가 `REJECTED`, `FAILED`, `ABANDONED`, `EXPIRED` |
| `failureBreakdown` | 고유 시도 | 실패를 `"단계/상태"`로 나눈 것. 예: `SEAT_HOLD/REJECTED`(선점 실패), `SEAT_HOLD/EXPIRED`(선점 만료), `PAYMENT/ABANDONED`(결제 포기), `SEAT_SELECTION/ABANDONED`(사용자 중단) |
| `bookingInProgressCount` | 고유 시도 | 그 밖(아직 끝나지 않은 시도) |
| `bookingCount`, `cancelCount` | 고유 예매 | 그 공연의 BOOKING · CANCEL 이벤트의 고유 `bookingId` |
| `checkInCount` | 티켓 | 입장 완료 티켓(`booking_history`의 COMPLETED) |
| `assessedUserCount`, `unassessedUserCount` | 고유 사용자 | 참여자 중 성공한 평가가 있는 / 없는 사용자 |
| `anomalyUserCount` | 고유 사용자 | 참여자 중 최신 이상 점수가 0.5 이상 |
| `averageCreditScore` | 고유 사용자 | 참여자의 현재 Credit 평균 |
| `usersByExpectedPolicy`, `expectedSanctionUserCount` | 고유 사용자 | 참여자의 예상 조치 |
| `sanctions` | — | 이 공연에서 실제로 적용된 제재. `recorded`는 서비스 기준 |

- 모집단: `bookingAttemptCount = bookingSuccessCount + bookingFailureCount + bookingInProgressCount`.
  시작(`STARTED/ENTERED`)이 확인된 시도만 세고, 마지막 상태는 `sequence`가 가장 큰 이벤트로 정합니다(예매 시도 조회와 같은 기준).
- 참여자는 그 공연의 예매 시도를 시작한 사용자입니다.
- **`anomalyUserCount`는 "이 공연에서 탐지된 건수"가 아닙니다.** AI 평가는 사용자 단위라 다른 공연에서의 행동도 반영됩니다.
- 같은 서비스 안에서만 집계합니다.

### GET /api/v1/admin/concerts/{concertId}/trends (신규)

| 파라미터 | 설명 |
|---|---|
| `serviceId` | 필수 |
| `intervalSeconds` | `60`(기본), `300`, `600`, `3600`. 그 밖은 400 |
| `from`, `to` | UTC 오프셋이 붙은 ISO-8601. `to` 기본값은 지금, `from` 기본값은 `to`에서 60개 버킷 앞. `from`은 간격의 배수로 내림 |

버킷은 최대 500개입니다. 넘거나 `to <= from`이면 400입니다. 빈 버킷도 0으로 들어 있습니다.

```json
{"serviceId":"demo-ticketing","concertId":"c1","from":"2026-11-24T05:00:00Z","to":"2026-11-24T05:03:00Z",
 "intervalSeconds":60,"sanctionRecorded":true,
 "buckets":[{"startsAt":"2026-11-24T05:00:00Z","attemptCount":2,"anomalyAssessmentCount":0,"sanctionAppliedCount":0},
            {"startsAt":"2026-11-24T05:01:00Z","attemptCount":1,"anomalyAssessmentCount":0,"sanctionAppliedCount":1},
            {"startsAt":"2026-11-24T05:02:00Z","attemptCount":0,"anomalyAssessmentCount":1,"sanctionAppliedCount":0}]}
```

| 값 | 정의 |
|---|---|
| `attemptCount` | 그 버킷에 시작된 고유 예매 시도 수 |
| `anomalyAssessmentCount` | 이 공연 참여자에게 저장된 이상 평가(점수 0.5 이상) 건수, 평가 시각 기준. 사용자가 이 공연에 처음 시도하기 **전**의 평가는 세지 않음 |
| `sanctionAppliedCount` | 이 공연에서 실제 적용된 제재 수(고유 정책 결정, 첫 적용 시각 기준) |

AI 평가는 사용자 단위이고 기본 60초 주기로 돕니다. 그래서 60초보다 잘게 나누지 않으며,
`anomalyAssessmentCount`는 "이 공연에서 탐지된 건수"가 아니라 "이 공연 참여자가 참여 이후 이상으로 평가된 건수"입니다.

### 정책 결정 요청 변경과 정책 적용 기록 API

- `POST /api/v1/users/{userId}/policy-decisions`: 선택 필드 `concertId`(최대 50자)를 받습니다. 없으면 기존과 같습니다.
  응답에 `concertId`가 추가됐고 `decidedAt`은 UTC(`Z`)입니다.
- `POST /api/v1/policy-applications`: 외부 서비스가 실제로 적용한 정책을 기록합니다.
  계약과 연동 방법은 [policy-application-integration.md](policy-application-integration.md)를 참고하세요.

### 저장 구조

| 테이블 | 변경 | 내용 |
|---|---|---|
| `risk_assessment` | 컬럼 6개 추가 | 평가 당시 AI에 보낸 Feature. 성공한 평가 전용이라는 점은 그대로 |
| `risk_assessment_attempt` | 신규 | 평가 시도 이력. OK는 `assessment_id`로 평가를 가리키고, 그 밖은 Feature와 사유를 직접 가짐 |
| `credit_calculation` | 신규 | Credit 산출 근거. 계산마다 1행 |
| `user_credit` | `latest_calculation_id` 추가 | 현재 점수를 만든 최신 산출 근거 |
| `policy_decision` | `service_id`, `concert_id` 추가 | 정책을 요청한 서비스와 공연 |
| `policy_application` | 신규 | 실제 정책 적용 기록. `(service_id, external_application_id)` UNIQUE |

관계: `risk_assessment_attempt.assessment_id → risk_assessment`, `credit_calculation.history_id → credit_history`,
`credit_calculation.assessment_id → risk_assessment`, `credit_calculation.source_calculation_id → credit_calculation`,
`user_credit.latest_calculation_id → credit_calculation`, `policy_application.decision_id → policy_decision`.

**적용 방법**

- 새 DB: `db/schema.sql`.
- 기존 DB: `db/manual/067-admin-query-storage.sql`을 한 번 적용합니다(056, 062 적용 후). 테이블과 컬럼을 추가만 하며
  기존 행을 바꾸거나 채우지 않습니다. 새 컬럼은 #67 이전 행에서 `null`입니다. 자동으로 실행되지 않습니다.
- 적용하지 않고 #67 코드를 실행하면 AI 평가 저장, Credit 평가, 정책 결정, 관리자 조회가 실패합니다.

### 제한 사항

- 실제 제재 통계는 외부 서비스가 적용 기록을 보내야 채워집니다. ticket-fds-demo-ticketing 연동은 별도 이슈입니다.
- 과거 데이터는 채우지 않습니다. #67 이전 평가의 Feature, 이전 Credit 이력의 산출 근거, 이전 정책 결정의 공연 ID는 `null`입니다.
- 예상 정책 집계는 이상 점수를 0.01 구간으로 묶어 계산합니다. 정책 임계값(0.50, 0.70, 0.85)이 0.01의 배수라 결과는 같습니다.
  임계값을 더 잘게 바꾸면 이 집계도 함께 바꿔야 합니다.
- 공연별 집계는 그 서비스의 이벤트 metadata(JSON)를 조회합니다. 이벤트가 많이 쌓이면 `concertId` 생성 컬럼과 인덱스를 검토해야 합니다.
- `keyword` 부분 검색은 앞쪽 와일드카드라 인덱스를 쓰지 못합니다. 서비스 범위로 먼저 좁혀집니다.

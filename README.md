# settlespan_payment

[![CI](https://github.com/sugowslt/settlespan_payment/actions/workflows/ci.yml/badge.svg)](https://github.com/sugowslt/settlespan_payment/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-253249?logo=kotlin&logoColor=B7A1FF)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-253249?logo=springboot&logoColor=90D65B)
![MySQL](https://img.shields.io/badge/MySQL-253249?logo=mysql&logoColor=83C9FB)

[SettleSpan](https://github.com/sugowslt/SettleSpan)의 결제 API입니다. 승인·취소 요청과 결제 상태 웹훅을 처리합니다. 결제 상태를 바꿀 때 정산 금액과 발행할 이벤트를 같은 트랜잭션에 기록합니다.

<picture>
  <source media="(max-width: 680px)" srcset="docs/images/overview-mobile.svg">
  <img src="docs/images/overview.svg" alt="다른 키로 승인 요청 2건을 동시에 전송: HTTP 200과 409가 각각 1건">
</picture>

[동시 승인](#두-요청이-동시에-승인을-시도하면) · [처리 구조](#처리-구조) · [상태 전이](#상태-전이-규칙) · [실행 방법](#실행-방법) · [통합 검증](https://github.com/sugowslt/SettleSpan/blob/main/scripts/check-cancellation.mjs)

## 두 요청이 동시에 승인을 시도하면

같은 결제에 서로 다른 멱등키로 승인 요청이 들어오면 두 요청 모두 `PENDING`을 읽을 수 있습니다. 상태를 읽고 나중에 저장하면 뒤늦게 저장한 키가 먼저 승인한 키를 덮어쓸 수 있습니다.

| [검토한 방법](docs/adr/2026-07-24-approval-concurrency-lock.md) | 같은 결제에 요청이 겹칠 때 |
| --- | --- |
| 애플리케이션 내부 잠금 | 서로 다른 서버로 들어온 요청은 같은 잠금을 공유하지 않습니다. |
| 상태를 조건으로 UPDATE | 먼저 바꾼 요청만 성공합니다. 나머지 요청이 같은 키인지 구분하려면 다시 조회해야 합니다. |
| 결제 행에 쓰기 잠금 | 앞선 요청이 끝날 때까지 기다린 뒤 승인 상태와 멱등키를 함께 확인합니다. |

같은 키에는 기존 결과를 돌려주고 다른 키는 거절해야 해서 행 잠금을 택했습니다. 그만큼 같은 결제에 몰린 요청은 대기할 수 있습니다.

[동시 승인 테스트](src/test/kotlin/com/sugowslt/paymentcoreapi/PaymentControllerIntegrationTest.kt)는 서로 다른 키로 두 요청을 동시에 보냅니다. 한 요청은 200, 다른 요청은 409를 받는지 확인합니다. 아웃박스에는 `PAYMENT_APPROVED`와 `SETTLEMENT_REQUESTED`가 각각 한 건만 남아야 합니다.

## 처리 구조

```mermaid
flowchart TD
    Client["결제 요청 · Vue 대시보드"] --> API["PaymentController"]
    API --> Service["PaymentService"]
    Service -->|"승인"| Guard["Redis 중복 진입 검사 · 선택"]
    Guard --> Lock["결제 행 잠금 · 멱등키 확인"]
    Service -->|"취소"| Lock
    Lock --> Gateway["PaymentGateway"]
    Gateway --> Local["로컬 승인·취소"]
    Gateway --> External["외부 결제사 HTTP 어댑터"]
    Webhook["결제 상태 웹훅"] --> Sync["PaymentWebhookService · 전송 ID 확인"]
    Gateway -->|성공| Tx["결제 상태와 기대 금액 기록"]
    Sync --> Tx
    Tx --> DB[("결제 DB · 승인 내역과 취소 이력")]
    Tx --> Box[("같은 트랜잭션의 아웃박스")]
    Worker["워커 또는 운영 API"] --> Publish["PaymentOutboxService"]
    Box --> Publish
    Publish -->|"approval-settlement 프로필"| Kafka["Kafka · 승인과 취소 토픽"]
    Kafka -.->|"발행 확인 후 PUBLISHED"| Box

    classDef api fill:#DBEAFE,stroke:#3976C9,color:#153565
    class API,Service,Gateway,Sync,Publish api
    classDef store fill:#EDE9FE,stroke:#8961CE,color:#452278
    class Lock,DB store
    classDef event fill:#FEF3C7,stroke:#C28B21,color:#703B09
    class Box,Kafka event
    classDef ok fill:#D1FAE5,stroke:#18966D,color:#064F3B
    class Tx,Guard ok
    classDef edge fill:#F1F5F9,stroke:#8392A6,color:#24364D
    class Client,Local,External,Webhook,Worker edge
```

[결제 서비스](src/main/kotlin/com/sugowslt/paymentcoreapi/service/PaymentService.kt)는 결제 행에 비관적 쓰기 잠금을 걸고 승인 상태와 멱등키를 확인합니다. Redis를 켜면 같은 결제와 키로 처리 중인 승인 요청은 DB 잠금을 기다리기 전에 `409 PAYMENT_IDEMPOTENCY_IN_PROGRESS`로 거절합니다. Redis에 연결할 수 없으면 DB에서 확인합니다.

| 요청 | 결과 |
| --- | --- |
| 승인 완료 후 같은 `Idempotency-Key`로 재요청 | 기존 승인 응답 반환 |
| 승인 완료 후 다른 `Idempotency-Key`로 재요청 | HTTP 409 |
| 1만 원 승인 후 3천 원 취소 | 승인 내역 유지, 3천 원 취소 이력 생성 |
| 남은 7천 원을 취소하는 웹훅 | 남은 금액만 조정하고 전액 취소로 전환 |
| 같은 웹훅 재전송 | 전송 ID로 중복 판정. 추가 차감 없음 |

## 정산 서비스에 넘기는 금액

수수료율 3%를 적용한 1만 원의 순정산액은 9,700원입니다. 다음 날 3천 원을 취소하면 원래 승인일의 9,700원을 바꾸지 않고 취소일에 −2,910원을 기록합니다. 같은 결제에 취소가 여러 번 발생하므로 각 조정에는 별도 취소 ID를 사용합니다.

> [!NOTE]
> [발행기](src/main/kotlin/com/sugowslt/paymentcoreapi/settlement/KafkaApprovalSettlementPublisher.kt)는 승인 스냅샷과 취소 이벤트를 서로 다른 토픽으로 보냅니다. 브로커의 응답은 이벤트 수신 확인입니다. 정산 반영 여부는 [기준일별 대사](https://github.com/sugowslt/SettleSpan/blob/main/docs/approval-settlement.md)로 확인합니다.

## 상태 전이 규칙

| 현재 상태 | 요청 | 처리 결과 |
| --- | --- | --- |
| `PENDING` | 승인 | `APPROVED` |
| `APPROVED` | 부분 취소 | `APPROVED` 유지, 취소 이력 추가 |
| `APPROVED` | 잔액 전부 취소 | `CANCELED` |
| 허용하지 않는 상태 전이 | 멱등 재요청 제외 | `409 INVALID_PAYMENT_STATUS_TRANSITION` |

승인·취소는 `PaymentGateway`가 성공으로 응답한 뒤 반영합니다. 결제 상태 웹훅은 전송 ID를 확인한 뒤 내부 상태를 보정합니다.

## 기술 스택

- Kotlin 1.9, Spring Boot 3.3
- JPA, H2 / MySQL
- springdoc OpenAPI
- Vue 3 + Vite

## 실행 방법

### 백엔드

JDK 17에서 `./gradlew test`로 H2 테스트를 실행합니다. [결제사 HTTP 테스트](src/test/kotlin/com/sugowslt/paymentcoreapi/gateway/HttpPaymentGatewayTest.kt)는 모의 서버로 승인·취소 요청과 장애 분류를 확인합니다.

```bash
./gradlew bootRun
```

- API: `http://localhost:8080`
- Swagger UI: `http://localhost:8080/swagger-ui.html`
- OpenAPI JSON: `http://localhost:8080/api-docs`

### 결제사 연동 설정

기본값은 `PAYMENT_GATEWAY_PROVIDER=local`입니다. 외부 요청 없이 결제 승인과 취소를 처리합니다. `prod` 프로필은 기본값이 `http`입니다. HTTP 어댑터는 HTTPS 주소(`PAYMENT_GATEWAY_BASE_URL`)와 인증 키(`PAYMENT_GATEWAY_SECRET_KEY`)를 모두 지정해야 시작합니다. 기존 결제사별 환경변수는 새 변수명으로 옮겨야 합니다.

승인과 취소 요청의 본문 및 인증 방식은 [HTTP 어댑터](src/main/kotlin/com/sugowslt/paymentcoreapi/gateway/HttpPaymentGateway.kt)에 정의돼 있습니다. 주소만 바꿔서 다른 결제사의 API를 사용할 수는 없습니다.

대시보드와 통합 검사는 `POST /api/v1/webhooks/payments`에 `X-Webhook-Transmission-Id` 헤더로 전송 ID를 보냅니다. 기존 수신 규격을 유지하려면 `PAYMENT_WEBHOOK_PATH`에 전체 경로를, `PAYMENT_WEBHOOK_TRANSMISSION_HEADER`에 헤더 이름을 지정하세요. 지정한 값이 기본값을 대체합니다. [전송 ID는 중복 확인용이며 발신자를 인증하지 않습니다.](docs/adr/2026-07-24-pg-webhook-reconciliation.md)

### OpenAPI 문서

Swagger UI에서 작업별로 API를 찾을 수 있습니다.

- `Payments`: 결제 생성·조회·승인·취소와 offset/cursor 조회
- `Payment Webhooks`: 결제 상태 웹훅 수신과 전송 ID 중복 검사
- `Internal Webhook Operations`: 웹훅 재처리와 지표 조회
- `Internal Outbox Operations`: 아웃박스 발행·재시도와 지표 조회
- `Internal Audit`: 내부 운영 작업 감사 이력

`PaymentControllerIntegrationTest`에서 문서 제목, 버전, 주요 API 경로를 확인합니다. [OpenAPI 계약 ADR](docs/adr/2026-08-02-openapi-contract.md)

### 대시보드

```bash
cd dashboard
npm install
npm run dev
```

- Dashboard: `http://localhost:5173`
- `/api` 요청은 Vite proxy로 `http://localhost:8080`에 전달됩니다.

### 로컬 의존성 컨테이너

MySQL 8.0과 Redis는 `compose.yaml`로 실행할 수 있습니다. 정산 DB의 호스트 포트 `3307`과 겹치지 않도록 결제 DB는 `3308`을 사용합니다.

```bash
docker compose up -d --build
docker compose ps
```

Compose는 API·MySQL·Redis를 함께 기동합니다. API 컨테이너는 MySQL과 Redis healthcheck가 통과한 뒤 시작하며, 상태는 `GET http://localhost:8080/api/v1/health`에서 확인할 수 있습니다.

```json
{"status":"ok","components":{"database":"up","redis":"up"}}
```

로컬 Spring Boot 프로세스에서 연결할 때는 다음 환경변수를 사용합니다.

```powershell
$env:SPRING_PROFILES_ACTIVE = "prod"
$env:DB_URL = "jdbc:mysql://localhost:3308/payment_core?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
$env:DB_USERNAME = "payment"
$env:DB_PASSWORD = "payment-password"
$env:DB_DRIVER_CLASS = "com.mysql.cj.jdbc.Driver"
$env:JPA_DIALECT = "org.hibernate.dialect.MySQLDialect"
$env:SPRING_FLYWAY_LOCATIONS = "classpath:db/migration/mysql"
$env:PAYMENT_GATEWAY_PROVIDER = "local"
$env:PAYMENT_WEBHOOK_REPLAY_TOKEN = "local-compose-test-token"
$env:PAYMENT_OUTBOX_WORKER_ENABLED = "false"
$env:REDIS_URL = "redis://localhost:6379"
$env:PAYMENT_IDEMPOTENCY_REDIS_ENABLED = "true"
```

컨테이너 종료는 `docker compose down`을 사용합니다. 이 compose 파일은 로컬 검증용이며 운영 배포 설정이나 외부 유료 서비스를 포함하지 않습니다.

Dockerfile은 JDK build stage에서 `bootJar`를 만들고 JRE runtime stage에는 실행 jar만 복사합니다. Windows 작업 트리의 Gradle wrapper 줄바꿈 차이는 build stage에서 정규화합니다.

### 로컬 부하 테스트

서버를 실행한 뒤 Node 내장 `fetch`로 조회 API에 동시 요청을 보냅니다. 스크립트는 평균·p50·p95·실패율을 출력합니다.

```powershell
$env:REQUESTS = "500"
$env:CONCURRENCY = "20"
npm run load-test
```

기본 대상은 `GET /api/v1/payments/cursor?size=20`입니다. `BASE_URL`, `LOAD_TEST_PATH`, `EXPECTED_STATUS`로 서버 주소, 경로, 예상 응답 코드를 바꿀 수 있습니다.

2026-07-26 기본 H2 환경에서 별도 워밍업 없이 서버 readiness 확인 후 100건·동시성 10으로 측정했습니다. Cursor 조회는 100건 모두 HTTP 200이었고, 평균 71.04ms, p50 14.26ms, p95 562.78ms, 최솟값 7.17ms, 최댓값 658.41ms, 실패율 0%였습니다. 이 결과는 단일 로컬 실행 조건의 기록이며 MySQL 운영 성능이나 처리량의 근거로 확대하지 않습니다.

### CI 검증 범위

GitHub Actions에서 백엔드와 Vue/Vite 대시보드를 빌드하고 H2와 MySQL 8.0 환경에서 각각 전체 테스트를 실행합니다. MySQL 테스트는 `db/migration/mysql`의 Flyway 스키마와 로컬 결제사를 사용합니다. 실제 PG API를 호출하지 않습니다.

### 승인과 정산의 설계 기준

| 항목 | 처리 방식 | 설계 기록 |
| --- | --- | --- |
| 승인 경합 | `payments.approval_idempotency_key`와 DB 행 잠금으로 승인 여부를 결정합니다. `PAYMENT_IDEMPOTENCY_REDIS_ENABLED=true`이면 잠금 전에 Redis `SET NX EX`로 중복 진입을 검사합니다. | [Redis 승인 멱등성 ADR](docs/adr/2026-07-26-redis-approval-idempotency.md) |
| 수수료 | `SettlementAmountCalculator`는 수수료율을 베이시스 포인트로 받습니다(`100 bps = 1%`). 수수료를 `HALF_UP`으로 소수 둘째 자리까지 반올림한 뒤 원금에서 뺍니다. | [정산 금액 계산 ADR](docs/adr/2026-07-26-settlement-amount-calculation.md) |
| 아웃박스 워커 | `PAYMENT_OUTBOX_WORKER_ENABLED`의 기본값은 일반 프로필에서 `false`, `prod`와 `approval-settlement`에서 `true`입니다. 로컬 Compose는 `false`로 지정합니다. | [운영 준비 ADR](docs/adr/2026-07-29-operations-readiness-next38-44.md) |

## 승인 정산 연동

승인 트랜잭션에서 `payment_settlements`에 기대 gross·net 금액을 보존하고, `SETTLEMENT_REQUESTED`를 아웃박스에 기록합니다. 기본 실행은 기존 로컬 발행기를 사용합니다. `approval-settlement` 프로필에서는 `KAFKA_BOOTSTRAP_SERVERS`에 지정한 Kafka의 `payment-approval-settlement.v1` 토픽으로 발행합니다. 브로커 응답을 받은 뒤 아웃박스 상태를 `PUBLISHED`로 변경합니다. [승인 정산 스냅샷 ADR](docs/adr/2026-07-26-settlement-ledger-approval-event.md)

```mermaid
sequenceDiagram
    actor Client as 결제 요청자
    participant API as 결제 API
    participant DB as 결제 DB
    participant Worker as 아웃박스 Worker
    participant Kafka as Kafka

    rect rgba(59, 130, 246, 0.13)
        Client->>API: 결제 승인 요청
        API->>DB: 승인 상태·기대 원장·아웃박스를 한 트랜잭션에 저장
        DB-->>API: 커밋 완료
        API-->>Client: 승인 응답
    end

    rect rgba(245, 158, 11, 0.13)
        Note over Worker,Kafka: approval-settlement 프로필의 비동기 발행
        Worker->>DB: 발행 대기 이벤트 조회
        Worker->>Kafka: SETTLEMENT_REQUESTED 발행
        alt 브로커가 발행을 확인
            Kafka-->>Worker: 발행 확인
            Worker->>DB: PUBLISHED 기록
        else 발행 실패 또는 확인 시간 초과
            Worker->>DB: 재시도 예약 또는 FAILED 기록
        end
    end
```

```powershell
$env:SPRING_PROFILES_ACTIVE = 'approval-settlement'
$env:KAFKA_BOOTSTRAP_SERVERS = '127.0.0.1:9092'
$env:PAYMENT_GATEWAY_PROVIDER = 'local'
.\gradlew.bat bootRun
```

운영 API에는 `X-Webhook-Replay-Token`을 전달합니다. `GET /api/v1/internal/approval-settlements?date=YYYY-MM-DD`는 한국 시간 기준 기대 원장을 조회합니다. `POST /api/v1/internal/approval-settlements/{paymentId}/replay`는 지정한 결제의 승인 정산 이벤트를 다시 발행합니다. 실제 반영 결과는 [정산 서비스](https://github.com/sugowslt/SettleSpan#settlespan_settlement)에서 조회합니다.

2026-12-10에는 H2 테스트 78개를 모두 통과했습니다. MySQL 8.0.44에서도 같은 결제를 서로 다른 키로 동시에 승인했을 때 두 요청의 응답 코드는 각각 200과 409였습니다. 기대 원장과 승인 이벤트는 각각 한 건만 남았습니다.

## 설계와 장애 기록

[정적 화면](viewer.html)은 빌드 없이 열 수 있습니다. API와 DB를 사용해 동작을 확인하려면 위 실행 방법을 따르세요.

### 동시성 제어와 외부 연동

| 동작 | 설계와 검증 |
| --- | --- |
| 승인 요청이 겹칠 때 | [결제 행 잠금](docs/adr/2026-07-24-approval-concurrency-lock.md) · [`PaymentServiceTest`와 저장소 메서드 불일치](docs/troubleshooting/2026-07-24-approval-idempotency-test-compile.md) |
| 결제사 응답이 실패할 때 | [결제사 연동 경계](docs/adr/2026-07-24-payment-gateway-boundary.md) · [4xx 거절과 5xx·timeout 재시도](docs/adr/2026-07-29-pg-gateway-failure-contract.md) · [모의 요청과 Basic 인증 오류](docs/troubleshooting/2026-07-24-pg-gateway-adapter-test.md) |
| 웹훅이 다시 도착할 때 | [전송 ID 검사와 상태 보정](docs/adr/2026-07-24-pg-webhook-reconciliation.md) · [원문 재처리와 지표 조회](docs/adr/2026-07-24-webhook-replay-operations.md) |

### 아웃박스 복구와 취소 정책

기본 프로필에서는 DB에 기록한 이벤트를 로컬 발행기로 보냅니다. [트랜잭션 아웃박스와 `운영 대시보드`](docs/adr/2026-07-24-transactional-outbox-local-operations.md)

아웃박스 발행에 일시적으로 실패하면 기본 3회까지 재시도하고, 초과 시 `FAILED`와 마지막 오류를 저장합니다. `PAYMENT_OUTBOX_MAX_RETRIES`와 `PAYMENT_OUTBOX_RETRY_DELAY_SECONDS`로 로컬 검증 정책을 조정할 수 있습니다. [재시도 정책 ADR](docs/adr/2026-07-24-outbox-retry-policy.md)

`FAILED` 이벤트는 `POST /api/v1/internal/outbox/{eventId}/retry`와 `X-Webhook-Replay-Token`으로 수동 복구할 수 있습니다. 대상 상태와 토큰을 검증한 뒤 `PENDING`으로 되돌립니다. [수동 복구 ADR](docs/adr/2026-07-24-outbox-manual-recovery.md)

결제 취소도 `PaymentGateway`를 거칩니다. `local`에서는 외부 요청을 보내지 않습니다. HTTP 어댑터의 취소 경로·취소 사유·멱등키·오류 재시도는 모의 서버로 검증했습니다. [PG 취소 ADR](docs/adr/2026-07-24-pg-cancellation-boundary.md)

전액 취소 후 같은 `Idempotency-Key`로 취소를 다시 요청하면 기존 `CANCELED` 응답을 반환합니다. 다른 키로 요청하면 `409`를 반환합니다. [취소 멱등성 ADR](docs/adr/2026-07-24-cancellation-idempotency.md)

취소 요청 본문은 `cancelReason`과 선택적인 `cancelAmount`를 받습니다. 부분 취소 중에는 `APPROVED` 상태를 유지하고, 누적 취소 금액이 결제 금액에 도달하면 `CANCELED`로 전환합니다. [부분 취소·이력 ADR](docs/adr/2026-07-24-partial-cancellation-history.md)

아웃박스 워커를 직접 켜려면 `PAYMENT_OUTBOX_WORKER_ENABLED=true`로 설정합니다. `PAYMENT_OUTBOX_WORKER_FIXED_DELAY_MS`로 실행 간격을 지정합니다. 여러 워커가 같은 이벤트를 가져가려 할 때는 DB 행 잠금으로 처리 순서를 정합니다. [아웃박스 워커 ADR](docs/adr/2026-07-24-outbox-worker-concurrency.md)

### 실행 환경과 운영 API

[Docker Desktop의 `dockerInference` 소켓 오류](docs/troubleshooting/2026-07-24-docker-inference-socket.md) · [대시보드 시작 시간 초과](docs/troubleshooting/2026-07-24-local-dashboard-startup-check.md) · [부분 취소 이력 테스트의 모의 반환값 오류](docs/troubleshooting/2026-07-24-partial-cancellation-test-mock.md)

2026-07-29 Docker image build에서 Windows CRLF Gradle wrapper가 Linux 컨테이너에서 `./gradlew: not found`로 인식된 오류가 있었습니다. Dockerfile build 단계에서 wrapper 줄바꿈을 정규화해 해결했습니다.

2026-07-29 Compose MySQL 측정에서는 800건·page size 20·각 60회 조건에서 Offset 평균 67.07ms/p95 83.10ms, Cursor 평균 63.46ms/p95 75.68ms가 관찰되었습니다. 단일 로컬 측정값이며 운영 성능의 보증값이 아닙니다.

내부 운영 API는 `X-Webhook-Replay-Token`을 공통 authorizer로 검증합니다. 아웃박스 발행·재등록과 웹훅 replay의 성공·실패는 traceId와 함께 감사 테이블에 기록되며, 최근 이력은 token이 필요한 `/api/v1/internal/audit-events`에서 확인할 수 있습니다. [내부 운영 보안·감사 ADR](docs/adr/2026-07-25-internal-operations-security-audit.md)

`운영 대시보드` 탭에서는 웹훅·아웃박스 지표와 최근 감사 이력을 함께 확인할 수 있습니다. 감사 이력에는 작업명, 대상, 결과, traceId, 실패 상세가 표시됩니다.

운영 프로필은 `SPRING_PROFILES_ACTIVE=prod`로 활성화합니다. 운영에서는 `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `PAYMENT_WEBHOOK_REPLAY_TOKEN`, [결제사 인증 키](src/main/resources/application.yml)를 환경변수로 주입하고, `PAYMENT_OUTBOX_WORKER_ENABLED` 기본값은 `true`입니다.

`prod` 프로필은 `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`가 없으면 시작하지 않으며, `DB_DRIVER_CLASS`와 `JPA_DIALECT`는 MySQL 기본값을 사용합니다. 다른 JDBC 드라이버나 방언을 사용할 때만 해당 환경변수를 별도로 덮어씁니다.

Flyway가 스키마를 관리하고 JPA는 `validate`만 수행합니다. 기본 H2 환경은 `db/migration/h2`의 V1~V3, `prod`는 `db/migration/mysql`의 V1~V4를 사용합니다. H2의 `CLOB`과 MySQL의 `TEXT`처럼 DB마다 다른 타입을 별도로 관리합니다. [Flyway 마이그레이션 ADR](docs/adr/2026-07-26-flyway-schema-migration.md)

### 페이지네이션 비교 기준

- Offset: `GET /api/v1/payments?page=0&size=20`
- Cursor(keyset): `GET /api/v1/payments/cursor?size=20`
- Cursor 요청의 다음 페이지는 응답의 `nextCursorId`를 `cursorId`로 전달합니다.

2026-07-24 H2 로컬 측정에서는 800건 적재, 10회 워밍업, 각 API 60회 호출 조건에서 다음 결과가 나왔습니다.

- Offset: 평균 3.66ms / p95 5.35ms
- Cursor: 평균 2.85ms / p95 4.21ms

이번 조건에서는 cursor가 평균 0.81ms, p95 1.14ms 낮았습니다. H2 인메모리·단일 로컬 클라이언트 측정이므로 MySQL 운영 성능이나 동시 부하 상황의 결론으로 확대하지 않습니다.

Vue 대시보드의 프로젝트 가이드 탭에서 결제 생명주기, 승인 멱등성, 웹훅 보정, 아웃박스 시나리오를 로컬 API로 실행할 수 있습니다. 단계별 요청·응답과 traceId도 표시합니다. [대시보드 설계 ADR](docs/adr/2026-07-24-project-walkthrough-dashboard.md)

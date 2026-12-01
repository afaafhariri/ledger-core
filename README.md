# Ledger Core — Event-Driven Digital Banking & Payment Microservices

A production-grade, fault-tolerant banking backend built with **Java 17**, **Spring Boot 3.2**, **Spring Cloud Gateway**, **Apache Kafka**, **MySQL 8 (Flyway)**, **Redis**, **Razorpay**, **Resilience4j**, and **OpenTelemetry / Zipkin / Prometheus**.

Designed around strict financial correctness: **immutable double-entry ledgering**, **pessimistic row locking**, **Transactional Outbox**, **end-to-end idempotency**, **custom stateless JWT auth**, **HMAC-SHA256 Razorpay webhooks**, and **SAGA orchestration with real-time sliding-window fraud detection & step-up OTP verification**.

---

## System Architecture

```mermaid
flowchart LR
    Client["Client / Web / Mobile"] -->|HTTPS + Bearer JWT| GW["API Gateway :8080\n(JWT Filter + Redis Rate Limit + Swagger UI)"]
    Razorpay["Razorpay Webhook"] -->|X-Razorpay-Signature\nHMAC-SHA256| GW

    GW -->|/api/v1/auth/**, /accounts/**| ACC["Account & Auth Service :8081\n(JWT, Pessimistic Lock, Double-Entry Ledger)"]
    GW -->|/api/v1/transactions/**| TX["Transaction Service :8082\n(SAGA, Outbox, Idempotency, OTP Sweeper)"]
    GW -->|/api/v1/payments/**| PAY["Payment Service :8083\n(Razorpay SDK, HMAC Webhooks, Outbox)"]

    TX -.->|Feign + Resilience4j + Internal Key| ACC
    PAY -.->|Feign + Resilience4j + Internal Key| ACC
    FRD["Fraud Detection Service :8084\n(Redis Sliding Window, Moving Avg, Balance)"] -.->|Feign + Resilience4j| ACC

    TX -->|Outbox Relay| K[("Apache Kafka\n+ .DLT Dead Letter Topics")]
    PAY -->|Outbox Relay| K
    K --> FRD
    FRD -->|fraud.check.clean / verification.required| K
    K --> TX
    K -->|transaction.completed / payment.completed / fraud.detected| ACC
    K --> NOTIF["Notification Service :8085\n(Idempotent Alerts + DLT)"]
```

---

## Transfer SAGA & Fraud Step-Up Sequence

```mermaid
sequenceDiagram
    actor User
    participant GW as API Gateway
    participant TX as Transaction Service
    participant ACC as Account Service
    participant K as Kafka (Outbox Relay)
    participant FRD as Fraud Detection
    participant N as Notification Service

    User->>GW: POST /api/v1/transactions/transfer (JWT + Idempotency-Key)
    GW->>TX: Forward with X-User-Id & X-User-Role
    TX->>ACC: PUT /deduct (X-Internal-Service-Key + Idempotent Ref)
    ACC-->>TX: BalanceChangeResponse (balanceBefore, balanceAfter)
    TX->>TX: Atomic TX: Save Transaction + Outbox(transaction.initiated) + IdempotencyRecord
    TX-->>User: 201 Created (PROCESSING)

    TX->>K: OutboxRelay publishes transaction.initiated
    K->>FRD: Evaluate Sliding-Window Velocity, Moving Avg, Pre-Debit 90% Drain

    alt Clean Transfer
        FRD->>K: fraud.check.clean
        K->>TX: Mark COMPLETED + Outbox(transaction.completed)
        K->>ACC: Idempotent Credit Receiver + Double-Entry Ledger
        K->>N: Debit & Credit Alerts
    else Suspicious Activity Detected
        FRD->>K: verification.required
        K->>TX: Generate SecureRandom 6-digit OTP (Redis 5m TTL) + PENDING_VERIFICATION
        K->>N: Send OTP Alert
        alt Valid OTP within 3 attempts
            User->>GW: POST /api/v1/transactions/{id}/verify?otp=XXXXXX
            GW->>TX: Mark COMPLETED + Outbox(transaction.completed)
        else 3 Wrong Attempts or Expired OTP (Auto-Compensated by Sweeper)
            TX->>ACC: PUT /credit (SAGA_REFUND) + Outbox(fraud.detected / transaction.refunded)
            K->>ACC: Block Account (on 3 wrong OTPs)
            K->>N: Refund / Account Blocked Alert
        end
    end
```

---

## Key Engineering Decisions & Trade-Offs

| Area | Implementation | Why This Matters |
| :--- | :--- | :--- |
| **Custom Stateless JWT vs Keycloak** | Self-contained `jjwt` (HS256) access tokens (15m) + Redis-backed rotating refresh tokens (7d) + access-token revocation blocklist at `api-gateway` | Avoids heavy external IdP operational overhead while demonstrating real token rotation, revocation, header-spoofing stripping, internal-endpoint blocking (`403`), and account ownership enforcement. |
| **Double-Entry Ledger & Pessimistic Locking** | `PESSIMISTIC_WRITE` row locking (`SELECT ... FOR UPDATE`) + `@Version` + append-only `ledger_entries` with unique `(reference_id, account_number, entry_type)` | Eliminates lost updates and double-spend race conditions under concurrent debits; every balance change is auditable and structurally idempotent. |
| **Transactional Outbox Pattern** | Domain state + `outbox_events` committed in one MySQL transaction; `@Scheduled` `OutboxRelay` publishes to Kafka with retry tracking | Solves the classic DB-vs-Kafka dual-write problem—no phantom debits or silently dropped events on broker outages. |
| **End-to-End Idempotency** | Required `Idempotency-Key` header (with SHA-256 request hash check -> `409 Conflict` on mismatch) + `processed_events` table in Kafka consumers | Safe client retries on network timeouts and safe at-least-once Kafka redeliveries without double transfers or double credits. |
| **Hardened Fraud & Step-Up OTP** | Redis Sorted-Set sliding window (`ZADD`/`ZREMRANGEBYSCORE`), true `(sum, count)` baseline without suspicious-txn poisoning, pre-debit balance ratio, `SecureRandom` OTP, 3-attempt lockout, and scheduled `OtpTimeoutSweeper` | Fixes post-debit balance skew, fixed-window boundary bursts, OTP re-entry bugs, and stranded funds when users ignore expired OTPs. |
| **Secured Razorpay Integration** | Live Razorpay Test Mode SDK + raw-body HMAC-SHA256 `X-Razorpay-Signature` verification (`MessageDigest.isEqual`) + pessimistic webhook lock + `payment.completed` consumer in `account-service` | Prevents spoofed payment webhooks and closes the full deposit loop by crediting the account and recording a `RAZORPAY_DEPOSIT` ledger entry. |
| **Resilience, Kafka DLQ & Observability** | Resilience4j `@CircuitBreaker` + `@Retry` (5xx only, ignoring 4xx) on Feign calls, Kafka `DefaultErrorHandler` + `DeadLetterPublishingRecoverer` (`<topic>.DLT`), OpenTelemetry/Zipkin traces, Prometheus metrics, aggregated Swagger UI | Prevents cascading failures, surfaces poison-pill messages in `.DLT`, and provides full distributed trace correlation (`[service,traceId,spanId]`). |

---

## Services & Ports

| Service | Port | Responsibility |
| :--- | :--- | :--- |
| `api-gateway` | `8080` | JWT verification, Redis rate limiting, internal route blocking, aggregated Swagger UI (`/swagger-ui.html`) |
| `account-service` | `8081` | Auth (`/api/v1/auth/**`), bank accounts, pessimistic locking, double-entry ledger, Flyway |
| `transaction-service` | `8082` | SAGA orchestrator, idempotent transfers, Transactional Outbox, Step-Up OTP & timeout sweeper |
| `payment-service` | `8083` | Razorpay order creation, HMAC-SHA256 webhooks, payment history, Transactional Outbox |
| `fraud-detection-service` | `8084` | Real-time sliding-window velocity, moving average anomaly, and 90% balance drain checks |
| `notification-service` | `8085` | Idempotent multi-topic alert dispatcher with `.DLT` routing |
| **Zipkin** | `9411` | Distributed trace explorer across Gateway -> Feign -> Kafka -> Consumers |
| **Prometheus** | `9090` | Scrapes `/actuator/prometheus` from all 6 services |
| **Kafka UI** | `8090` | Inspect live Kafka topics and `.DLT` Dead Letter Topics |

---

## Quick Start

1. **Configure environment**:
   ```bash
   cp .env.example .env
   # Add your Razorpay Test Mode keys (or set RAZORPAY_MOCK_ENABLED=true for offline demos)
   ```

2. **Build and launch the full stack**:
   ```bash
   docker compose up --build -d
   ```

3. **Explore UIs**:
   - **Aggregated Swagger UI**: http://localhost:8080/swagger-ui.html
   - **Zipkin Traces**: http://localhost:9411
   - **Prometheus Metrics**: http://localhost:9090
   - **Kafka UI**: http://localhost:8090

---

## End-to-End Demo Flow (`curl`)

```bash
# 1. Register & get JWT access token
TOKEN=$(curl -s -X POST http://localhost:8080/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"fullName":"Alice","email":"alice@bank.com","phone":"9999999999","password":"Password123!"}' \
  | jq -r '.accessToken')

# 2. Create two bank accounts (writes INITIAL_DEPOSIT double-entry ledger records)
ACC1=$(curl -s -X POST http://localhost:8080/api/v1/accounts \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"accountHolderName":"Alice","email":"alice@bank.com","phone":"9999999999","accountType":"SAVINGS","initialDeposit":10000}' \
  | jq -r '.accountNumber')

ACC2=$(curl -s -X POST http://localhost:8080/api/v1/accounts \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"accountHolderName":"Alice Savings","email":"alice@bank.com","phone":"9999999999","accountType":"CURRENT","initialDeposit":1000}' \
  | jq -r '.accountNumber')

# 3. Execute an idempotent transfer (triggers SAGA + Outbox + Fraud Check + Receiver Credit)
curl -X POST http://localhost:8080/api/v1/transactions/transfer \
  -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: transfer-001" \
  -H "Content-Type: application/json" \
  -d "{\"senderAccountNumber\":\"$ACC1\",\"receiverAccountNumber\":\"$ACC2\",\"amount\":1500,\"description\":\"Monthly savings\"}"

# 4. Inspect immutable double-entry ledger statement
curl -H "Authorization: Bearer $TOKEN" \
  "http://localhost:8080/api/v1/accounts/$ACC1/ledger"

# 5. Create an idempotent Razorpay deposit order
curl -X POST http://localhost:8080/api/v1/payments/create-order \
  -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: deposit-001" \
  -H "Content-Type: application/json" \
  -d "{\"accountNumber\":\"$ACC1\",\"amount\":2500,\"description\":\"Wallet top-up\"}"
```

---

## Running the Automated Test Suite

Every microservice includes JUnit 5 + Spring Boot tests validating Flyway migrations (`ddl-auto: validate`), concurrency locking, JWT & gateway security, Transactional Outbox & idempotency, SAGA OTP compensation, sliding-window fraud detection, and Razorpay HMAC webhook security:

```bash
for svc in account-service transaction-service payment-service fraud-detection-service notification-service api-gateway; do
  mvn -f "$svc/pom.xml" test
done
```

| Service | What's Tested |
| :--- | :--- |
| `account-service` | JWT issuance/expiry/tampering, refresh token rotation, full HTTP security filter chain & ownership (`401`/`403`), **20-thread concurrent debit pessimistic lock test** (`SUM(ledger) == balance`), daily limit enforcement, Flyway `V1`–`V2`, Razorpay `payment.completed` deposit credit |
| `transaction-service` | Flyway `V1`–`V3`, atomic Outbox enqueue & relay, `Idempotency-Key` replay & `409 Conflict`, consumer deduplication, 3-attempt OTP lockout + block + SAGA refund, state-guard re-entry protection, `OtpTimeoutSweeper` auto-refund |
| `payment-service` | Flyway `V1`–`V2`, raw-body HMAC-SHA256 `X-Razorpay-Signature` verification over HTTP (`401` vs `200`), webhook idempotency & Outbox enqueue, order `Idempotency-Key` replay & `409 Conflict`, ownership checks |
| `fraud-detection-service` | Redis Sorted-Set sliding-window velocity, true moving average without suspicious baseline poisoning, pre-deduction 90% balance drain check |
| `notification-service` | Event deduplication and strict payload validation propagating poison pills to `.DLT` |
| `api-gateway` | External internal-endpoint blocking (`403`), spoofed `X-User-*`/`X-Internal-Service-Key` stripping, JWT validation, Redis revoked-token rejection (`401`) |

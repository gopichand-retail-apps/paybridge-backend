# PayBridge Backend Architecture

Maintained in this independent Git repository at **docs/architecture.md**. Updated **2026-11-09**. The guide covers the implemented stack, interfaces, data model, operational limits, and release requirements.

## Contents

1. [Scope, users, and repository boundary](#1-scope-users-and-repository-boundary)
2. [Context, containers, and trust boundaries](#2-context-containers-and-trust-boundaries)
3. [Source ownership and module map](#3-source-ownership-and-module-map)
4. [Screens, navigation, and lifecycle](#4-screens-navigation-and-lifecycle)
5. [Primary workflows and recovery](#5-primary-workflows-and-recovery)
6. [Domain, persistence, and data ownership](#6-domain-persistence-and-data-ownership)
7. [API and internal contracts](#7-api-and-internal-contracts)
8. [Security, privacy, and egress](#8-security-privacy-and-egress)
9. [Design, accessibility, and platform adapters](#9-design-accessibility-and-platform-adapters)
10. [Build, checks, and deployment](#10-build-checks-and-deployment)
11. [Architecture decisions and tradeoffs](#11-architecture-decisions-and-tradeoffs)
12. [Requirements traceability](#12-requirements-traceability)
13. [Dated verification and limitations](#13-dated-verification-and-limitations)
14. [Extension rules and companion repository](#14-extension-rules-and-companion-repository)

## 1. Scope, users, and repository boundary

A payment lifecycle simulator for synthetic merchants, operators, and auditors.

Simulated authorization/capture/refund flows, payment lookup, webhook delivery/retry, and reconciliation.

This repository owns the Spring Boot / Java 17 API and H2 state. UI rendering belongs to the separate frontend. The service validates and executes the domain operations described below.

There are two independent Git roots for this application, each with its own README and architecture guide. A parent app/workspace folder is a checkout convenience. Use synthetic records; current local services remain on loopback.

### Boundaries

```mermaid
flowchart LR
  Merchant[Merchant, operator, auditor] --> Browser[React console :5601]
  Browser -->|mock default: same-origin Vite proxy| Vite[Vite proxy :5601]
  Vite -->|session cookie, CSRF, request ID| API[Spring Boot API :5602]
  Browser -.->|explicit API origin: credentialed CORS| API
  API --> Store[(H2 local or PostgreSQL profile)]
  API --> Simulator[Deterministic payment simulator]
  API --> Outbox[Transactional webhook outbox]
  Outbox --> Delivery[Signed in-process delivery adapter]
  Delivery --> Receiver[Webhook receiver and deduplication]
  API --> Audit[Audit event records]
  API --> Logs[Structured stdout logs]
  Browser -->|Minimal ui.error event| API
```

The payment simulator is an in-process adapter. There is no external processor, live payment, analytics collector, or card-data store in this prototype.

The build-time `VITE_IS_MOCK` switch defaults to `true` and selects the API origin only. Local
mock mode uses the same-origin Vite proxy; a deployed mock build requires an explicit
`VITE_MOCK_API_BASE_URL`. Live mode requires `VITE_REAL_API_BASE_URL`; neither mode falls back
to the other. Both modes load allowed profiles from `/api/v1/auth/profiles` and establish
server-managed sessions through `/api/v1/auth/profile-login`. The content model supplies
presentation labels only. The mode never creates identity, account/payment state, or idempotency
values in the browser; payment and tender flows remain sandbox-only.

## 2. Context, containers, and trust boundaries

```mermaid
flowchart LR
  U["PayBridge user"] --> F["React and Vite frontend - port 5601"]
  F -->|"API requests across an untrusted browser boundary"| A["Spring Boot / Java 17 API - port 5602"]
  A --> D["H2 - app-owned local persistence"]
  M["Validated public content model"] --> F
```

The API is the data authority, but only the identity/ownership controls actually implemented below can be relied on. CORS is not authentication.

### Containers

- **Frontend:** React 19, TypeScript, Vite, Zod response validation, cookie-based API calls. `VITE_IS_MOCK` defaults to true at build time. Both modes fetch profile choices from the selected API and use server-managed sessions and API-owned payment data. Local mock development uses Vite's `/api` and `/actuator` proxy to port 5602 unless a mock API origin is explicitly configured.
- **API:** Spring Boot controllers, validation, exact-origin credentialed CORS, Spring Security session/CSRF, application service, payment simulator, webhook signer/receiver, JDBC repository, Flyway migrations, structured logging, and health endpoint.
- **Database:** file-backed H2 for local development and tests; PostgreSQL profile for a separately provisioned database.

## 3. Source ownership and module map

| Owner/path                                                                                                                                                                                                                                                                                                                                                                                                                    | Responsibility                                                               |
| ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------- |
| [src/main/java/com/paybridge/PayBridgeApplication.java](../src/main/java/com/paybridge/PayBridgeApplication.java)                                                                                                                                                                                                                                                                                                             | Spring Boot process entry                                                    |
| [src/main/java/com/paybridge/api/AuthController.java](../src/main/java/com/paybridge/api/AuthController.java)<br>[src/main/java/com/paybridge/api/ClientTelemetryController.java](../src/main/java/com/paybridge/api/ClientTelemetryController.java)<br>[src/main/java/com/paybridge/api/OperationsController.java](../src/main/java/com/paybridge/api/OperationsController.java)                                             | HTTP adapters and public request handling                                    |
| [src/main/java/com/paybridge/service/PaymentApplicationService.java](../src/main/java/com/paybridge/service/PaymentApplicationService.java)<br>[src/main/java/com/paybridge/service/WebhookDeliveryService.java](../src/main/java/com/paybridge/service/WebhookDeliveryService.java)<br>[src/main/java/com/paybridge/service/WebhookReceiverService.java](../src/main/java/com/paybridge/service/WebhookReceiverService.java) | Application/domain services; verify individual transaction/permission owners |
| [src/main/java/com/paybridge/service/IdempotencyRaceRetry.java](../src/main/java/com/paybridge/service/IdempotencyRaceRetry.java) | Re-runs an idempotent write once, outside its transaction, after it lost a same-key race |
| [src/main/java/com/paybridge/persistence/PaymentRepository.java](../src/main/java/com/paybridge/persistence/PaymentRepository.java)<br>[src/main/java/com/paybridge/persistence/RefundRepository.java](../src/main/java/com/paybridge/persistence/RefundRepository.java)<br>[src/main/java/com/paybridge/persistence/WebhookReceiptRepository.java](../src/main/java/com/paybridge/persistence/WebhookReceiptRepository.java)<br>[src/main/java/com/paybridge/persistence/ReconciliationRepository.java](../src/main/java/com/paybridge/persistence/ReconciliationRepository.java)<br>[src/main/java/com/paybridge/persistence/AuditRepository.java](../src/main/java/com/paybridge/persistence/AuditRepository.java)<br>[src/main/java/com/paybridge/persistence/JdbcMapping.java](../src/main/java/com/paybridge/persistence/JdbcMapping.java)<br>[src/main/java/com/paybridge/persistence/WebhookOutboxRepository.java](../src/main/java/com/paybridge/persistence/WebhookOutboxRepository.java) | Aggregate persistence boundaries (intents/overview, refunds, webhook receipts, reconciliations, audit, shared JDBC mapping, and webhook outbox) |
| [src/main/java/com/paybridge/config/SecurityConfig.java](../src/main/java/com/paybridge/config/SecurityConfig.java)                                                                                                                                                                                                                                                                                                           | Security/session configuration and synthetic identity                        |
| [src/main/java/com/paybridge/api/ApiExceptionHandler.java](../src/main/java/com/paybridge/api/ApiExceptionHandler.java)<br>[src/main/java/com/paybridge/config/RequestCompletionFilter.java](../src/main/java/com/paybridge/config/RequestCompletionFilter.java)                                                                                                                                                              | Safe error handling and request logging                                      |
| [src/main/resources/db/migration/V1__core_schema.sql](../src/main/resources/db/migration/V1__core_schema.sql)<br>[src/main/resources/db/migration/V2__synthetic_demo_data.sql](../src/main/resources/db/migration/V2__synthetic_demo_data.sql)<br>[src/main/resources/db/migration/V3__normalize_merchant_display_names.sql](../src/main/resources/db/migration/V3__normalize_merchant_display_names.sql)<br>[src/main/resources/db/migration/V4__refund_actor_and_remaining_balance.sql](../src/main/resources/db/migration/V4__refund_actor_and_remaining_balance.sql)                     | Ordered Flyway schema/seed migrations                                        |
| [src/main/resources/application-postgres.properties](../src/main/resources/application-postgres.properties)<br>[src/main/resources/application-test.properties](../src/main/resources/application-test.properties)                                                                                                                                                                                                            | Local/postgres profile configuration                                         |
| [pom.xml](../pom.xml)                                                                                                                                                                                                                                                                                                                                                                                                         | Java/dependency/build/quality gate authority                                 |
| [docs/openapi.yaml](../docs/openapi.yaml)                                                                                                                                                                                                                                                                                                                                                                                     | Published request/response contract source                                   |
| [src/test](../src/test)                                                                                                                                                                                                                                                                                                                                                                                                       | Existing test/support directory; configured does not mean rerun              |
| [.github/workflows](../.github/workflows)                                                                                                                                                                                                                                                                                                                                                                                     | Configured CI; hosted outcomes require separate verification                 |

The source map follows the existing framework directories and test placement.

## 4. Screens, navigation, and lifecycle

This repository has no rendered screens. It supports the frontend through the HTTP/domain contracts in sections 5–7. Its lifecycle entry, response/error mapping, session behavior where present, and storage ownership are listed in section 3. Startup health is http://127.0.0.1:5602/actuator/health; that configured address is not evidence of a running service. Persistent state is owned by this backend; preserve existing database files during changes.

## 5. Primary workflows and recovery

### User scenarios

#### Merchant completes an approved payment

**Actor and precondition:** A merchant is signed into a local workspace profile and owns the target merchant account. The selected processor outcome is synthetic.

1. The merchant creates an intent with an amount in minor units, currency, description, and idempotency key.
2. The API validates the request, checks merchant ownership, and persists the intent and audit event.
3. The merchant requests authorization. The processor adapter returns its configured synthetic outcome; approval moves the intent to `AUTHORIZED`, while a decline moves it to `DECLINED`.
4. An authorized intent can be captured. The API updates captured amounts and writes a webhook outbox event in the same transaction.
5. The merchant delivers the pending event. The in-process adapter signs the exact payload, and the receiver verifies and deduplicates it.
6. An operator reconciles expected captures/refunds against received signed events. A matching ledger produces `MATCHED`; missing events produce `PENDING`, and differences produce `MISMATCH`.

The flow is idempotent for state-changing commands. A retry with the same key and payload returns the prior result; reuse with a different payload is rejected. No processor network call or transfer of funds occurs.

#### Merchant handles a declined authorization

**Actor and precondition:** A merchant creates an intent with the decline outcome selected in the processor simulator.

The API records a declined attempt and leaves the intent in `DECLINED`. Capture is rejected as an invalid state transition. The merchant can inspect the failure reason/state and create a new intent for a later attempt; this workflow does not claim that a real issuer or processor declined a payment.

#### Operator reviews an authorization and refund

**Actor and precondition:** An operator is signed in and the intent is within the operator's allowed portfolio scope.

The operator can void an authorized intent or record a refund up to the captured, unrefunded amount. Each command requires an idempotency key, is checked against the state machine, and creates an audit record. Refunds update the internal ledger only; no external funds are moved.

#### Auditor inspects payment history

**Actor and precondition:** An auditor is signed in with read-only permissions.

The auditor can search intents and inspect intent details, webhook verification, reconciliation results, and audit history. Create, authorize, capture, void, refund, delivery, and reconciliation mutations are denied server-side.

### Critical sequence

```mermaid
sequenceDiagram
  actor Merchant
  participant UI as React console
  participant API as Spring Boot API
  participant DB as H2 or PostgreSQL
  participant Sim as Payment simulator
  participant Hook as Signed webhook receiver
  actor Operator

  Merchant->>UI: Create synthetic intent
  UI->>API: POST /api/v1/payment-intents + idempotency key
  API->>DB: Insert intent and audit event
  API-->>UI: CREATED intent
  Merchant->>UI: Simulate authorization and capture
  UI->>API: POST authorize, then capture
  API->>Sim: Deterministic approve/decline
  Sim-->>API: Synthetic result
  API->>DB: Update state and enqueue outbox event
  API-->>UI: Updated intent
  Merchant->>UI: Deliver pending webhook
  UI->>API: POST webhook-deliveries
  API->>Hook: Stored bytes, PayBridge-Signature t=now,v1=HMAC(t.body)
  Hook->>DB: Verify, then insert the receipt once (duplicate bytes acknowledged, changed bytes 409)
  API->>DB: Record the attempt and the event's new status
  Operator->>UI: Reconcile intent
  UI->>API: POST reconcile + idempotency key
  API->>DB: Compare amounts and save reconciliation/audit record
  API-->>UI: MATCHED, PENDING, or MISMATCH
```

## 6. Domain, persistence, and data ownership

The API owns the current persistence boundary. Keep database engines, schema/migration order, exact-money rules where applicable, and transaction invariants consistent with executable source.

### Data model

```mermaid
erDiagram
  MERCHANT ||--o{ PAYMENT_INTENT : owns
  PAYMENT_INTENT ||--o{ PAYMENT_ATTEMPT : authorizes
  PAYMENT_INTENT ||--o{ PAYMENT_CAPTURE : captures
  PAYMENT_INTENT ||--o{ PAYMENT_REFUND : refunds
  PAYMENT_INTENT ||--o{ WEBHOOK_OUTBOX : publishes
  WEBHOOK_OUTBOX ||--o{ WEBHOOK_DELIVERY_ATTEMPT : records
  PAYMENT_INTENT ||--o{ WEBHOOK_EVENT : receives
  PAYMENT_INTENT ||--o{ RECONCILIATION : reconciles
  PAYMENT_INTENT ||--o{ IDEMPOTENCY_RECORD : protects
  MERCHANT ||--o{ AUDIT_EVENT : scopes
```

Money is represented as integer minor units with USD enforced by validation and database constraints. Payment intent transitions and captured/refunded amount invariants are enforced by the application service and database constraints.

### Refund records (PB-02)

`payment_refunds` rows now carry the actor that recorded the refund (`actor_id`) and the refundable balance left immediately after it (`remaining_after_minor`). Both columns are nullable (migration V4 is an expand step), so refunds recorded before V4 stay readable and are reported with a null actor and balance; the API never invents either. The reference shown to users is the refund row id.

A refund runs in one transaction in this order: the guarded `UPDATE payment_intents ... WHERE captured_amount_minor - refunded_amount_minor >= :amount` first, then the refund row, the outbox event, the idempotency record and the audit event. The update takes the row lock, so two overlapping refunds serialize on the intent: the second re-evaluates the guard after the first commits and is rejected with `REFUND_EXCEEDS_CAPTURE`. A rejected attempt returns before anything else is written. `remaining_after_minor` is read from the locked row after the update, so it is exact under overlap. `ck_payment_intent_refund` (`refunded <= captured`) remains as a second, independent barrier.

### Webhook delivery lifecycle (PB-03)

`webhook_outbox` (migration V5) holds the event exactly as it will be signed: `payload_json` and `occurred_at` are written once when the capture or refund commits and are never rebuilt, so a retry carries the same bytes. Only the delivery timestamp changes: each attempt signs `t + "." + body` with the current time, and the receiver's five-minute replay window applies to that `t`, not to `occurred_at`. `webhook_delivery_attempts` keeps one row per attempt (`UNIQUE(event_id, attempt_no)`) with outcome `DELIVERED`, `DUPLICATE`, `REJECTED` or `ERROR`.

```mermaid
stateDiagram-v2
  [*] --> PENDING: capture or refund commits the outbox row
  PENDING --> DELIVERED: attempt acknowledged (DELIVERED or DUPLICATE)
  PENDING --> PENDING: attempt failed, fewer than 8 made, next_attempt_at set
  PENDING --> FAILED: eighth attempt failed
  PENDING --> RESOLVED: operator resolves with a reason
  FAILED --> DELIVERED: operator redelivers and it succeeds
  FAILED --> RESOLVED: operator resolves with a reason
  DELIVERED --> [*]
  RESOLVED --> [*]
```

```mermaid
sequenceDiagram
  participant Caller as Operator, merchant or sweeper
  participant Delivery as WebhookDeliveryService
  participant Outbox as webhook_outbox and attempts
  participant Receiver as WebhookReceiverService
  participant Receipts as webhook_events

  Caller->>Delivery: deliver or redeliver an event
  Delivery->>Outbox: claim the next attempt number (atomic increment)
  Delivery->>Receiver: stored bytes and PayBridge-Signature t=now,v1=HMAC
  Receiver->>Receipts: INSERT receipt ON CONFLICT DO NOTHING
  alt receipt inserted
    Receiver-->>Delivery: DELIVERED
  else receipt already exists
    Receiver->>Receipts: read stored payload hash
    Receiver-->>Delivery: DUPLICATE for the same bytes, 409 WEBHOOK_EVENT_CONFLICT otherwise
  end
  Delivery->>Outbox: attempt row and new status in one transaction
  Note over Delivery,Outbox: If that write fails the attempt is recorded as ERROR ACK_FAILED and retried. The receipt already exists, so the retry is acknowledged as DUPLICATE and the projection is applied once.
```

**Retry.** A failed attempt (rejected by the receiver, a server-side error, or a lost acknowledgement) leaves the event `PENDING` with `next_attempt_at` set to the attempt's finish time plus a delay of 30 s doubling to at most 30 min, with jitter that keeps between half and all of the delay (`WebhookRetryPolicy`, on the injected `Clock`). The eighth failed attempt marks the event `FAILED`. `WebhookRetrySweeper` retries only events that already failed once and are due, at most 20 per run; `paybridge.webhook.sweep.enabled=false` switches it off (the test profile does). A new event is not sent until a merchant or operator delivers it, as before. Manual delivery ignores `next_attempt_at`.

**Resolution.** An operator can redeliver a `PENDING` or `FAILED` event (the same bytes, a new attempt) or resolve it with a reason (4 to 160 characters). Resolving records who, when and why and writes one audit event; it does not deliver the event, so reconciliation still compares delivered receipts and a resolved event whose amount was never delivered keeps showing a mismatch. `DELIVERED` and `RESOLVED` events answer 409 to both actions. Both actions are OPERATOR only and scoped like the payment (another merchant's payment is 404).

**Apply once.** The receiver inserts the receipt with `ON CONFLICT DO NOTHING`. The caller that inserted it returns `DELIVERED`; any other caller re-reads the stored hash and returns `DUPLICATE` for the same bytes or 409 for different bytes, so two concurrent deliveries of one event never produce a 500. The receiver never writes the payment's status, so a late older event cannot move a payment backwards.

**Legacy rows.** V5 keeps every V4 row. A `PENDING` event queued before V5 has `occurred_at = created_at` and no stored body; its body is serialized once on its first delivery and then kept. The migration rebuilds `webhook_outbox` because V1's status check has no name that is portable across H2 and PostgreSQL.

**Not covered.** Two API instances would both sweep: attempt numbers stay distinct and the receipt is applied once, but the same event may be sent twice. Delivery to other applications is out of scope; the receiver is in-process.

## 7. API and internal contracts

The repository contract is [docs/openapi.yaml](../docs/openapi.yaml). Keep public paths, status/error envelopes, headers, payload validation, and compatibility tied to that source.

Requests must use the implemented routes and validation. PB-02 adds one additive read route, `GET /api/v1/payment-intents/{intentId}/refunds`, which returns the refund history newest first together with the captured, refunded and remaining refundable amounts. It reuses the intent scope check: a merchant sees only its own intents, another merchant's intent returns 404, and an unauthenticated caller receives 401. Existing routes, payloads, status codes and webhook events are unchanged.

PB-03 adds `GET /api/v1/payment-intents/{intentId}/webhook-deliveries` (status, attempts and next retry per event) and two OPERATOR-only commands, `POST .../webhook-deliveries/{eventId}/redeliver` and `POST .../webhook-deliveries/{eventId}/resolve`. It also changes the receiver's signature header from `X-PayBridge-Signature: sha256=<hex>` to `PayBridge-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of t + "." + body>`; the receiver is in-process, so there are no other senders.

## 8. Security, privacy, and egress

Current release limitation: **No processor is contacted and no funds move. Formatting, durable webhook secrets, identity, and hosting still need work. The additional responsive check that failed at baseline passed on 2026-11-24 after PB-04.**

Only the local simulator controls in the current source are implemented. CORS, a role label, and mode selection do not provide a new production identity boundary.

**Host allow-list (PB-R2).** `HostAllowListFilter` is the first filter in the chain, ahead of `RequestIdFilter` and Spring Security, and covers the health endpoint, every API route and the webhook receiver. A request whose Host header is not `127.0.0.1`, `localhost` or `[::1]` (any port) or a name in `PAYBRIDGE_ALLOWED_HOSTS` gets 421 `{"code":"HOST_NOT_ALLOWED"}` with `Cache-Control: no-store`, and no request id, session or audit record. That closes DNS rebinding against the loopback API. `PAYBRIDGE_ALLOWED_HOSTS` is a comma-separated list of host names; `*`, schemes, ports and paths stop startup. A request with no Host header (HTTP/1.0) is judged by the server name the container reports.

Keep private credentials out of public models, browser bundles, logs, URLs, and source archives. No additional runtime network destination or external service is configured. Keep logs limited to the source-defined request/trace and safe aggregate fields. Backups, retention, deletion, and real-user ownership need explicit product/operations decisions before external exposure.

## 9. Design, accessibility, and platform adapters

There is no visual rendering or native package in this API repository. Preserve safe errors and stable contracts so the frontend can present accessible recovery states. Hardware scanning, banking/payment rails, shipping providers, and native integrations remain limited to what the current source actually implements; simulator behavior is not device/provider integration.

## 10. Build, checks, and deployment

Use Java **17** and Maven **3.9.16** with [pom.xml](../pom.xml). `mvn.cmd -B -ntp -Dspring.profiles.active=test verify` uses the configured isolated test profile. Run local startup through the existing README command; inherited DEBUG must be removed only in newly launched Java processes. Java verification was not rerun for the documentation updates. Maven dependency installation needs registry access.

The API remains loopback-only. Direct-start storage is `.local/paybridge` relative to this repository.

CI configuration is listed in section 3. Run the configured checks before merging or releasing. Deployment requires separate verification of the selected hosting environment.

## 11. Architecture decisions and tradeoffs

### Implemented Design Patterns and Invariants

- **Layered modular monolith:** versioned Spring controllers validate requests; application/domain services own payment transitions; repositories persist within explicit transaction boundaries.
- **Ports/adapters for simulated processing:** authorization delegates to a deterministic local simulator. No PAN/CVV, external processor credentials, live payment call, or real funds are part of the adapter.
- **State machine and money invariants:** only permitted transitions are accepted; captured/refunded totals remain bounded; all money uses integer minor units and USD.
- **Idempotent commands:** create/authorize/capture/void/refund/reconcile bind keys to request hashes. Same-payload retries return prior results; conflicting key reuse does not repeat the operation.
- **Same-key races (PB-01):** two overlapping requests with one key can both pass the replay check. The loser fails on the unique constraint or a guarded update and rolls back completely. `PaymentController` runs each keyed write through `IdempotencyRaceRetry`, outside the `@Transactional` boundary, which re-runs it once; the second attempt sees the winner's committed record and replays its result. Only `DuplicateKeyException` and a 409 `PAYMENT_STATE_CONFLICT` or `INVALID_PAYMENT_TRANSITION` are retried. Business rejections such as `REFUND_EXCEEDS_CAPTURE`, and a second loss, are returned unchanged.
- **Transactional outbox and apply-once receipts (PB-03):** capture/refund state and the outbox row, with its frozen body, commit atomically; delivery is signed per attempt, every attempt is recorded, and the receipt is inserted at most once per event ID (a unique-key conflict is a duplicate acknowledgement, not an error) before reconciliation reads it.
- **Authorization and audit:** the API derives role/principal from the server session, scopes merchants, rejects auditor mutations, and records allowlisted audit events. The UI is not an authorization boundary.
- **Aggregate repository split within shared service transactions (PB-D1):** persistence is organized by aggregate (`PaymentRepository`, `RefundRepository`, `WebhookReceiptRepository`, `ReconciliationRepository`, `AuditRepository`, `WebhookOutboxRepository`, and package-private `JdbcMapping`) while `@Transactional` remains on `PaymentApplicationService`, `WebhookOperationsService`, and `WebhookReceiverService`. All repositories share Spring's `JdbcTemplate` / `DataSourceTransactionManager` connection, so splitting aggregates does not fragment any transaction boundary (including `RefundRepository.updateRefund` locking `payment_intents` before `RefundRepository.insertRefund` reads the locked balance in `PaymentApplicationService.refund`).

The two Git repositories remain separate. Each owns one maintained README and this repository-local architecture guide. Shared application behavior may be described here for contract context, but implementation changes belong to the owning source module.

## 12. Requirements traceability

| Capability                       | Acceptance                                                        | Owner/path                                                  | Current status                                                | Evidence                               | Risk                                                                                                                                                                                     |
| -------------------------------- | ----------------------------------------------------------------- | ----------------------------------------------------------- | ------------------------------------------------------------- | -------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Repository-local architecture    | Guide available in this checkout and linked from README           | docs/architecture.md; README.md                             | Documented and validated                                      | File, link, and diagram checks         | Keep documentation consistent with source changes                                                                                                                                        |
| API composition and domain state | Preserve existing workflows and failure states                    | src/main/java/com/paybridge/api/ApiDtos.java and source map | Implemented; application verification limits are listed below | Current source and existing app design | No processor is contacted and no funds move. Formatting, durable webhook secrets, identity, and hosting still need work. The additional responsive check that failed at baseline passed on 2026-11-24 after PB-04. |
| PB-01 intent keys (API)          | Same key and request returns the original result, concurrently too; a changed request returns 409; a foreign merchant sees no record | PaymentApplicationService, IdempotencyRaceRetry, PaymentController | Implemented 2026-11-24 | PaymentOverlapIntegrationTest; PaymentWorkflowIntegrationTest | The retry is process-local; no shared admission across instances |
| PB-02 refund cap and history     | Overlapping refunds never total more than captured; a rejected attempt has no monetary effect; history shows actor, reason, reference, currency, amount and remaining balance | PaymentRepository, PaymentApplicationService, V4 migration | Implemented 2026-11-24 | PaymentOverlapIntegrationTest; RefundHistoryIntegrationTest | Refunds recorded before V4 have no actor or remaining balance |
| PB-03 delivery receipts          | An event's body and time are fixed when it is queued; every attempt is recorded; failures retry up to 8 times with backoff, then FAILED; operators can redeliver the same bytes or resolve with a reason (one audit event); two concurrent deliveries of one event give one DELIVERED and one DUPLICATE; the replay window applies to the signed time, not the event time | WebhookDeliveryService, WebhookReceiverService, WebhookSignatureService, WebhookRetryPolicy, WebhookOperationsService, WebhookOutboxRepository, V5 migration | Implemented 2026-12-06 | WebhookDeliveryOperationsIntegrationTest; WebhookReceiverConcurrencyIntegrationTest; WebhookAcknowledgementLossIntegrationTest; WebhookOutboxRepositoryTest; WebhookDeliveryServiceTest | Single instance only; PostgreSQL not exercised; legacy PENDING rows serialize their body at first delivery, not at migration |
| PB-R2 Host allow-list            | A foreign Host gets 421 HOST_NOT_ALLOWED on health, an API route and the receiver; loopback names pass on any port; names in PAYBRIDGE_ALLOWED_HOSTS pass; a wildcard or malformed entry stops startup | src/main/java/com/paybridge/config/HostAllowListFilter.java | Implemented | HostAllowListFilterTest, HostHeaderIntegrationTest | Trusts the Host header the container reports; a reverse proxy must pass the original Host or list its own name. |
| PB-R6b Spring Boot 3.5.16        | Parent and e2e plugin version match; the test and JaCoCo gates still pass | pom.xml, ../paybridge-frontend/playwright.config.ts | Implemented | mvn test jacoco:check: 162 tests, 0 failures | Newest 3.5.x patch at 2026-12-06; no PostgreSQL run. |
| PB-D1 repository split           | `PaymentRepository` split by aggregate under 300 lines per file with no fragmented transaction boundary and all 95% JaCoCo class gates kept | PaymentRepository, RefundRepository, WebhookReceiptRepository, ReconciliationRepository, AuditRepository, JdbcMapping, pom.xml | Implemented 2026-12-06 | `mvn -B -Dspring.profiles.active=test verify`: 162 tests, 80 classes analyzed, JaCoCo gates met; `check-source-lines.sh` exit 0 | Single instance only; PostgreSQL not exercised. |
| Public deployment                | Verified identity, data durability, recovery, and hosted behavior | Existing deployment/API boundaries                          | Needs separate hardening/verification                         | No new hosted evidence                 | Local checks do not establish production readiness                                                                                                                                       |

## 13. Dated verification and limitations

Last documentation review: **2026-11-09**. The checks below distinguish documentation validation from application and deployment testing.

- Repository-local guide, README link, source-path references, section/contents anchors, and Mermaid syntax: passed documentation validation.
- New application tests/builds, coverage, dependency audits, browser/device accessibility/performance, hosted CI, and Vercel deployment: **not rerun for the documentation updates**.
- Frontend production builds passed on 2026-11-09 with Node 24.15.0. Build success does not establish that all application quality gates pass.
- Outstanding baseline limit: No processor is contacted and no funds move. Formatting, durable webhook secrets, identity, and hosting still need work. The additional responsive check that failed at baseline passed on 2026-11-24 after PB-04.

### Round D follow-up PB-D1 (2026-12-06)

Branch `feature/pb-03-delivery-receipts` (continuing from `70d5dc0`), Maven 3.9.16 on JDK 21 (project target Java 17), isolated in-memory H2.

- Split `PaymentRepository.java` (480 lines) by aggregate into `PaymentRepository.java` (242 lines: intents, idempotency, attempts, captures, void, overview), `RefundRepository.java` (73 lines), `WebhookReceiptRepository.java` (78 lines), `ReconciliationRepository.java` (78 lines), `AuditRepository.java` (52 lines), and `JdbcMapping.java` (43 lines), and split `PaymentApplicationServiceTest.java` (422 lines) into `PaymentApplicationServiceTest.java` (315 lines) and `PaymentApplicationServiceReconcileTest.java` (200 lines). Added all five new persistence classes to both 95% JaCoCo class-gate rules in `pom.xml`.
- `mvn -B -Dspring.profiles.active=test verify`: exit 0, **162 tests, 0 failures, 0 errors, 0 skipped**, 80 classes analyzed, all bundle (90%) and critical-class (95%) JaCoCo gates met. `sh scripts/check-source-lines.sh`: exit 0.

### Round C slice PB-03, PB-R2, PB-R6 (2026-12-06)

Branch `feature/pb-03-delivery-receipts` from `main` at `e35811c`, workspace Node 24.15.0 and Maven 3.9.16 on JDK 21 (project target Java 17), isolated in-memory H2.

- `mvn -B -q -Dspring.profiles.active=test test jacoco:report@report jacoco:check@check`: exit 0, **162 tests, 0 failures, 0 errors, 0 skipped**, JaCoCo gates met (90% bundle, 95% critical classes) on Spring Boot 3.5.16. `sh scripts/check-source-lines.sh`: exit 0.
- Not run: PostgreSQL (the postgres profile and its Flyway V5 on PostgreSQL), more than one API instance (two sweepers or two receivers racing on one database), hosted CI. The apply-once receipt and the claim of an attempt number are written to hold across instances on a database with a unique key, but only H2 was exercised.
- The owner's local H2 file migrates to V5 on the API's next restart; a running API started before this change still uses the old jar.

### Stage B slice PB-01, PB-02, PB-04 (2026-11-24)

Branch `feature/pb-01-payment-intent-keys` from `main` at `7aa207a`, workspace Node 24.15.0 and Maven 3.9.16 on JDK 21 (project target Java 17), isolated in-memory H2.

- `mvn -B -ntp -Dspring.profiles.active=test test jacoco:report@report jacoco:check@check`: **79 tests passed** (61 at baseline), and every JaCoCo bundle and class gate was met. The `package` phase could not run because a locally running API held the build jar; the jacoco report and check run without it.
- `sh scripts/check-source-lines.sh`: passed.
- Overlap tests run 12 rounds each through the real controllers and H2 on separate connections. Two overlapping refunds on one balance: one 200, one 409, one refund row, one outbox event. That test passed before any fix, so no overspend race was found; a mutation that removed the guard made it fail (the loser then hit the CHECK constraint with a 500). Same-key create, refund and capture overlaps failed before the fix (500, 500 and 409) and pass after it.
- Not run: PostgreSQL, a multi-instance deployment, and hosted CI.

The baseline results below record earlier validation. Re-run the listed commands against the current revision before release.

Previously recorded application verification:

### Verification status

The 2026-11-01 local run passed 72 frontend tests with **95.72% statements, 92.13% branches,
91.71% functions, and 96.88% lines**, and 60 backend tests with **100% JaCoCo instructions,
99.54% branches, 100% methods, and 100% lines**. The API client, mode configuration, and money
module have frontend 95% per-file thresholds. The backend enforces 95% class-level thresholds for
payment application/state transitions, the simulator, webhook processing/signatures, profile
catalog/auth, persistence, and security.

The Playwright payment workflow passed 1/1 in each mode on isolated ports with in-memory H2. The
backend CI enforces Java line length and Maven coverage gates; frontend CI currently does not run
the cross-repository E2E workflow. Neither CI nor local tests validate production PostgreSQL,
identity, or a real processor.

## 14. Extension rules and companion repository

Start with [README.md](../README.md) and this guide. The companion repository is [paybridge-frontend](https://github.com/gopichand-retail-apps/paybridge-frontend); clone the pair as siblings when using the existing local integration/model contract. This guide is inside the current repository and does not depend on a parent-folder architecture file to exist.

Update this guide when owned source, routes, persistence, identity, UI states, egress, or deployment behavior changes. Coordinate public contract changes with the companion repository and tests. Preserve existing data, run isolated checks with synthetic records, record failures, and review release and infrastructure changes before publication.

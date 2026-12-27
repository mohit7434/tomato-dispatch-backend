# Tomato Dispatch Backend — Architecture

Modular Spring Boot monolith centered on PostgreSQL as the source of truth for money, status, offers, and rider capacity, paired with Redis for single-trip rider pings, geospatial search, a Redis Stream dispatch queue, Pub/Sub fan-out, surge signals, and atomic rate limiting.

---

## 1. System Diagram

```mermaid
flowchart LR
    C[Clients & Simulator.java] -->|HTTPS / REST / SSE| S[Spring Security<br/>Dual Filter Chains]
    P[Payment Gateway] -->|POST /api/payments/webhook<br/>HMAC-SHA256| S

    S --> RL[RateLimitInterceptor<br/>Redis Lua Token Bucket]
    RL --> API[14 Controllers<br/>48 Routes + / + /actuator/health]

    API --> ORD[Order & Payment Services<br/>State Machine · Idempotency · Audit]
    API --> DSP[Dispatch & Offer Services<br/>Workers · Sweepers · Reconciler]
    API --> TRK[TrackingService<br/>SSE Registry · EtaThrottle]
    API --> SUP[SupportService<br/>4 Read-Only Tools · AnswerGuard]
    API --> OPS[Admin · DelayScanJob · SurgeService]

    ORD --> PG[(PostgreSQL 17<br/>Flyway V1–V6)]
    DSP --> PG
    OPS --> PG
    SUP --> PG

    DSP <--> RD[(Redis 8 / Valkey<br/>Geo · Heartbeat · Stream<br/>Pub/Sub · Surge · Lua Buckets)]
    RL <--> RD
    OPS <--> RD
    TRK <-->|Pub/Sub| RD
    TRK -->|text/event-stream| C

    SUP -.->|optional x-goog-api-key| GEM[Gemini REST API<br/>gemini-3.5-flash-lite]
    SUP -->|fallback on error/blank key| RB[RuleBasedAnswerer]
```

### Request Pipeline
1. **Security (`SecurityConfig.java`) — two stateless filter chains:**
    - **`@Order(1)` (`trackingFilterChain`)** matches `/api/orders/*/track` only. Accepts an `ACCESS` token in `Authorization: Bearer ...` or a 60-second order-scoped `STREAM` token in `?token=...`, rejecting requests that send both. A full `ACCESS` token passed in `?token=` is rejected with `401`.
    - **`@Order(2)` (`securityFilterChain`)** accepts `ACCESS` tokens only on protected routes, permits `/`, `/docs`, `/v3/api-docs/**`, `/swagger-ui/**`, `/api/auth/**`, `GET /actuator/health`, and `POST /api/payments/webhook`, gates `/api/eval/**` and `/simulate` behind `EVAL_ENABLED`, restricts `/actuator/**` and `/api/admin/**` to `ADMIN`, and closes with `.anyRequest().denyAll()`.
    - Both chains permit `DispatcherType.ASYNC` and `DispatcherType.ERROR` so SSE completion and error dispatches never become `403`.
    - Services enforce ownership after role checks (for example, another user's order returns `404` so existence is not leaked, and `/me` routes take identity strictly from the JWT).
2. **Rate Limiting (`RateLimitInterceptor` + `RedisTokenBucket`):** Runs after Spring Security so authenticated limits key on `user_id`, while auth endpoints (`/register`, `/login`, `/refresh`) key on client IP (`X-Forwarded-For` is ignored unless `RATE_LIMIT_TRUST_FORWARDED_FOR=true`). Exceeded buckets return `429` with `Retry-After`. If Redis is unavailable, requests fail open with rate-limited `WARN` logging.
3. **Unified Errors (`GlobalExceptionHandler`):** All MVC, security, validation, and rate-limit errors return RFC 9457 **`ProblemDetail`** JSON with `code` and `errors` fields (`SNAKE_CASE` globally).

---

## 2. Package Layout

| Package | Responsibility |
| :--- | :--- |
| `auth` | Registration, login (equalized timing on wrong email/password), token refresh, BCrypt, HS256 JWT (`ACCESS` / `STREAM`), dual filter chains, `AdminBootstrap` |
| `customer` | Profile (`GET`/`PUT /api/customers/me`) and order history |
| `restaurant` | Browsing, open/closed toggle, menu CRUD with soft deletes, incoming kitchen orders |
| `rider` | Profile, single-round-trip GPS pings (`202`), offline toggle (`409` while carrying orders), presence sweeper |
| `order` | Idempotent `POST /api/orders`, `OrderStateMachine`, locked status updates, audit trail, server-side pricing |
| `payment` | Payment initiation (`UPI`/`CARD`), HMAC-SHA256 webhook verification (5 min replay window), idempotent events, refunds, eval-only mock simulator |
| `dispatch` | Redis Stream worker (`dispatch:queue`), radius search (`3 → 5 → 8 km`), DB-locked offers (`30 s` TTL), retry/timeout/reconcile sweepers |
| `tracking` | Order-scoped stream tokens, `TrackingRegistry`, Redis Pub/Sub subscriber, `EtaCalculator`, `EtaThrottle`, `15 s` heartbeats |
| `support` | `SupportTools` (`get_order`, `get_order_events`, `get_rider_location`, `get_eta`), `RuleBasedAnswerer`, `GeminiSupportAi`, `AnswerGuard`, `DelayClassifier`, `DelayScanJob` |
| `surge` | Precision-5 `Geohash`, `SurgeService` demand/supply calculation and cache |
| `ratelimit` | Atomic Redis Lua token bucket, `RateLimitInterceptor`, configurable per-group limits |
| `admin` | Partner onboarding (start closed/offline), ops views for stuck orders and `REFUND_PENDING` queue |
| `eval` | Test actor creation (`EVAL_ENABLED=true` only) |
| `common` | OpenAPI config (`/docs`), scheduling config, `RootController` (`/` → `/docs`), RFC 9457 `GlobalExceptionHandler` |

---

## 3. Data Model

### PostgreSQL 17 (Source of Truth — Flyway `V1`–`V6`)
Every monetary figure, order state, audit row, payment event, offer transition, and rider slot count lives in PostgreSQL.

| Migration | Scope |
| :--- | :--- |
| `V1__core_schema.sql` | Identity & partner tables (users with unique email, restaurants, menu items, riders) |
| `V2__orders_items_audit.sql` | Orders, `order_items` (price snapshots preserving historical totals), status audit rows (who, when, action, why), and idempotency support |
| `V3__payments.sql` | Payments (`UPI`/`CARD`, `REFUND_PENDING` handling) and webhook event deduplication |
| `V4__customer_profile.sql` | Customer profile and default delivery address (copied onto each order at placement) |
| `V5__dispatch_location.sql` | Offers, rider location/assignment fields, and capacity/offer uniqueness constraints |
| `V6__delay_reports.sql` | Persisted `delay_reports` written by `DelayScanJob` |

*(See `src/main/resources/db/migration/V1__core_schema.sql` through `V6__delay_reports.sql` for exact column definitions and indexes.)*

**Key database-enforced invariants:**
- **Unique user email:** concurrent sign-ups with the same email let one succeed and return `409 EMAIL_TAKEN` to the other.
- **Locked order transitions:** competing mutations lock the order row and apply conditional updates on the expected status; only one succeeds and the loser receives `409`.
- **Single active/accepted offer per order:** database rules allow at most one open offer and one accepted offer per order, blocking duplicate rider assignments across competing workers or riders.
- **No over-capacity riders:** `UPDATE ... WHERE active + 1 <= capacity` backed by a `CHECK` constraint prevents `active > capacity`; slots are returned once on `DELIVERED` or `CANCELLED`.
- **DB-clock offer expiry:** late accepts after `30 s` return `409 OFFER_EXPIRED` checked against the database clock, even before the sweeper ticks.

### Redis 8 / Valkey (Ephemeral State, Messaging & Rate Limits)

| Key / Channel | Purpose | Lifecycle / Cadence |
| :--- | :--- | :--- |
| `riders:geo` | Geospatial index (`GEOSEARCH`) for nearby rider lookup | Updated in the single-round-trip ping; cleaned on offline sweep |
| `riders:heartbeat` | Last ping timestamp per rider | Swept every `5 s`; offline after `60 s` |
| `dispatch:queue` | Redis Stream carrying ready-order dispatch jobs | Enqueued after DB commit; read by `2` `DispatchWorker`s |
| `dispatch:retry` | Delayed retries (`5 s × attempts`, capped at `30 s`) | Swept every `1 s` |
| `dispatch:offer-timeouts` | Pending offer deadlines (`30 s` TTL) | Swept every `1 s` |
| `surge:cells` | Demand/supply signal per geohash-5 cell (~5 × 5 km) | Recomputed every `30 s` |
| `ratelimit:<group>:ip:<ip>` | Auth token buckets (per IP) | Self-expiring TTL; Redis server clock |
| `ratelimit:<group>:user:<user_id>` | Authenticated route token buckets (per user) | Self-expiring TTL; Redis server clock |
| Tracking Pub/Sub channel | `status`, `location`, and throttled `eta` events | Fanned out to SSE sinks on every app instance |

---

## 4. Background Jobs & Cadences

| Component | Interval | Responsibility |
| :--- | :--- | :--- |
| `DispatchWorker` (`2` workers) | Event-driven (blocking read) | Consumes `dispatch:queue`, expands search radius by surge, creates `30 s` offers |
| Offer-timeout sweeper | `1 s` | Expires unanswered `30 s` offers and advances to the next eligible rider |
| Retry sweeper | `1 s` | Re-queues orders waiting after "no rider free" backoff (`5 s × attempts`, max `30 s`) |
| Reconciler | `10 s` | Finds `READY` orders with no rider (untouched ≥ `5 s`) and re-queues them if a Redis job was dropped |
| Rider offline sweeper | `5 s` | Marks riders with no ping for `60 s` offline and expires their open offers (preserving active deliveries) |
| Delay scan (`DelayScanJob`) | `60 s` | Evaluates active orders against 6 delay thresholds and writes `delay_reports` |
| Surge scan (`SurgeService`) | `30 s` | Updates `surge:cells` from waiting orders vs. free rider slots |
| Tracking heartbeat | `15 s` | Writes SSE comment heartbeats so proxies do not drop idle streams |

---

## 5. Core Runtime Flows

### A. Order Placement, Payment & State Machine
`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` (`CANCELLED` allowed until pickup).
1. `POST /api/orders` requires `Idempotency-Key`, checks restaurant open (`409 RESTAURANT_CLOSED`) and item availability (`400 ITEM_UNAVAILABLE`), snapshots menu prices into `order_items`, and copies the customer's current address. Same key + same body replays the original order; different body returns `422`.
2. `POST /api/payments/webhook` verifies HMAC-SHA256 (`WEBHOOK_SECRET`) and 5-minute timestamp tolerance (`401`), deduplicates event ID (`409 DUPLICATE_EVENT`), checks amount (`422` saves nothing), and marks duplicate or post-cancel payments as `REFUND_PENDING`.
3. `POST /api/orders/{id}/accept` requires payment (`409 PAYMENT_REQUIRED`). Rejecting or cancelling a paid order triggers an automatic refund in the same transaction. Every transition records an audit row.

### B. Dispatch, Offer Races & Recovery
1. Transitioning to `READY` commits first, then publishes a job to the `dispatch:queue` Redis Stream.
2. Workers check `surge:cells` for the restaurant's precision-5 cell to pick the starting radius (`3 km` normal, `5 km` `HIGH`, `8 km` `SEVERE`), query `riders:geo` nearest first (up to `50` per radius), and filter in PostgreSQL for online riders with a free slot, no open offer, and no prior offer for that order.
3. Accepting, declining, timing out (`30 s`), and cancelling all execute transactionally in PostgreSQL, keeping `riders.active` accurate even under simultaneous requests.
4. Declines trigger immediate offer progression to the next eligible rider; timeouts fire via the `1 s` sweeper and DB-clock guard; lost Redis jobs are caught by the `10 s` reconciler.

### C. Live Tracking (SSE + ETA Throttling)
1. Browsers call `POST /api/orders/{id}/track-token` for a 60-second order-scoped `STREAM` token (because `EventSource` cannot attach custom `Authorization` headers).
2. Connecting to `GET /api/orders/{id}/track` sends an initial snapshot (status, rider position, ETA) and subscribes to Redis Pub/Sub so any instance can stream updates from any rider ping.
3. ETA = `straight-line distance × 1.3` at `20 km/h`, plus remaining prep time. `EtaThrottle` emits an `eta` event only when the estimate shifts by at least `30 s`.
4. Streams emit `15 s` heartbeats (max lifetime `30 min`) and close cleanly after `DELIVERED` or `CANCELLED`. Disconnected clients resynchronize from the snapshot on reconnect.

### D. Support Assistant & Delay Classifier
1. `DelayScanJob` classifies 6 reasons: `PAYMENT_PENDING` (>10 m), `RESTAURANT_SLOW_TO_ACCEPT` (>5 m), `PREP_OVERRUN` (> `prep_minutes + 5 m`), `NO_RIDER` (>5 m), `RIDER_SLOW_TO_PICKUP` (>15 m), and `IN_TRANSIT_DELAY` (> `1.5×` expected travel).
2. `POST /api/support/ask` reads real facts through **4 caller-scoped, read-only tools**: `get_order`, `get_order_events`, `get_rider_location`, and `get_eta`.
3. With `GEMINI_API_KEY` blank, `RuleBasedAnswerer` responds immediately. With a key set, `GeminiSupportAi` calls Gemini (up to `3` tool rounds, `8 s` timeout, key in `x-goog-api-key` header) and replies in the caller's language; `AnswerGuard` rejects any claim contradicting actual order status and falls back to the rule-based template on error, timeout, or mismatch.

---

## 6. Key Design Trade-offs

| Decision | Chosen Approach | Alternative | Rationale |
| :--- | :--- | :--- | :--- |
| Topology | Modular monolith (14 packages) | Microservices | Real ACID transactions across orders, payments, offers, and rider slots; simpler deployment |
| Rate limiting | Atomic Redis Lua token bucket | Bucket4j dependency | Zero extra dependency (`pom.xml` unchanged), shared Redis server clock, avoids Spring Boot 4 / Lettuce version friction |
| Concurrency locks | PostgreSQL row locks, constraints & DB clock | Redis distributed locks | Ties correctness to the durable source of truth; Redis failure degrades speed/limiting rather than corrupting state |
| Dispatch queue | Redis Stream + `10 s` DB reconciler | Kafka / RabbitMQ | Avoids extra broker infrastructure while remaining recoverable against dropped jobs |
| Real-time stream | SSE + Redis Pub/Sub | WebSockets + STOMP | Unidirectional updates fit standard HTTP/proxies with native reconnection and no broker overhead |
| Stream auth | 60 s order-scoped `STREAM` JWT in `?token=` | Full `ACCESS` token in URL | Minimizes exposure in browser history/proxy logs while keeping `EventSource` working |
| Surge pricing | Signal-only radius widening (`3 → 5 → 8 km`) | Dynamic price multiplier | Avoids checkout price surprises and refund drift while helping clear busy cells |
| Support AI | Optional Gemini + 4 read-only tools + rule fallback | LLM-only assistant | `$0` baseline mode, deterministic resilience when rate-limited or offline, status guard limits hallucinations |
| ETA math | Haversine × `1.3` at `20 km/h` + prep remaining | External routing API | Predictable latency, no paid keys, easy to unit test and swap behind an interface later |
| Load harness | Single-file JDK `Simulator.java` (virtual threads) | k6 / JMeter | Full stateful multi-actor workflows (HMAC webhooks, SSE, ignored offers, SQL invariant checks) with zero extra installs |

---

## 7. Verified Load Snapshot & Next Steps

From **`sim-20261227-001414`** (`200` orders over `120 s`, `100` riders × capacity `2`, `10` restaurants, `x10` city speed, `363 s` run):
- `195 DELIVERED`, `5 CANCELLED`, `0` stuck, `0` errors, `0` `429`s.
- `0` double assignments, `0` over-capacity/leaked slots (cross-checked in PostgreSQL), `7/7` idempotent replays, `19/19` ignored offers expired (matched SQL count).
- `x10` speed timings: time to rider `avg 33.3 s` / `p95 63.7 s`; placed to delivered `avg 132.3 s` / `p95 207.6 s`.
- `5/5` SSE streams completed (`snapshot: 5`, `status: 25`, `location: 65`, `eta: 61`).

**Planned improvements:** external routing engine for ETA (e.g., OSRM), multi-instance SSE load testing, Prometheus/OpenTelemetry metrics with correlation IDs, coordinated `SmartLifecycle` shutdown order for Redis consumers vs. `LettuceConnectionFactory`, and automated GitHub Actions CI.

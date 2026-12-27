# Tomato Dispatch Backend

Food-delivery order, payment, dispatch, live-tracking, and support backend built for concurrency safety and clear operational guarantees.

- **What it does:** Runs the full order lifecycle across four roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`) with idempotent order placement, HMAC-verified payment webhooks, race-safe rider dispatch with 30-second offer timeouts, SSE live tracking with throttled ETA updates, delay detection, optional Gemini-backed support (with rule-based fallback), geohash-5 surge signals, and distributed rate limiting.
- **How it's built:** Java 25 (virtual threads), Spring Boot 4.0.0, PostgreSQL 17 with Flyway (`V1`–`V6`), Redis 8 (Geo index, heartbeats, Redis Stream dispatch queue, Pub/Sub fan-out, surge cache, and atomic Lua token buckets), Nimbus JOSE JWT, RFC 9457 `ProblemDetail` errors, springdoc OpenAPI (`/docs`), and a standalone JDK `Simulator.java` load harness.
- **What I'd do next:** Swap the road-factor ETA calculator behind a routing engine interface (e.g., OSRM), load-test multiple replicas behind a reverse proxy for cross-instance SSE fan-out, export Micrometer/Prometheus metrics with structured request IDs, coordinate graceful `SmartLifecycle` shutdown order for Redis consumers, and add GitHub Actions CI running the unit and Testcontainers suites on every PR.

## Live Demo

- **Swagger UI (public, works in incognito):** `https://tomato-dispatch-backend-s0xi.onrender.com/docs` *(replace after Render deploy; `/` redirects to `/docs`)*
- **Health check:** `https://tomato-dispatch-backend-s0xi.onrender.com/actuator/health`
- *(Free-tier note: on Render Free, the web service spins down after ~15 minutes idle and typically takes ~1 minute to wake on the first request.)*

## Local Setup

### Prerequisites
- JDK 25 (Temurin recommended)
- Docker Desktop (for PostgreSQL, Redis, and Testcontainers tests)

### 1. Start PostgreSQL and Redis
```powershell
docker compose up -d
docker compose ps
```
Starts `postgres:17` on `localhost:5432` (`tomato` / `tomato` / `tomato`) and `redis:8` on `localhost:6379`.

### 2. Set environment variables
Local defaults in `src/main/resources/application.yml` match `docker-compose.yml`, so only set secrets/admin credentials when testing auth or admin flows (see [`.env.example`](.env.example)):

```powershell
$env:JWT_SECRET = "replace-with-a-random-32-plus-byte-secret"
$env:WEBHOOK_SECRET = "replace-with-a-separate-webhook-secret"
$env:ADMIN_EMAIL = "admin@tomato.local"
$env:ADMIN_PASSWORD = "replace-with-12-to-72-char-password"
# Optional: leave blank for rule-based support answers
$env:GEMINI_API_KEY = ""
$env:GEMINI_MODEL = "gemini-3.5-flash-lite"
```

### 3. Run the server
```powershell
.\mvnw.cmd spring-boot:run
```
Flyway runs migrations `V1`–`V6` automatically on startup. Open `http://localhost:8080/` (redirects to `/docs`) or `http://localhost:8080/actuator/health`.

### 4. Run tests
```powershell
# Full suite (114 tests; requires Docker Desktop for Testcontainers)
.\mvnw.cmd clean test

# Unit tests only (105 tests; skips Docker test groups)
.\mvnw.cmd test -DexcludedGroups=race,docker
```

### 5. Run with Docker
```powershell
docker build -t tomato-dispatch-backend .
docker run --rm -p 8080:8080 `
  -e DB_URL=jdbc:postgresql://host.docker.internal:5432/tomato `
  -e REDIS_HOST=host.docker.internal `
  -e JWT_SECRET=replace-with-a-random-32-plus-byte-secret `
  -e WEBHOOK_SECRET=replace-with-a-separate-webhook-secret `
  tomato-dispatch-backend
```

### 6. Run the load simulator
See [`simulator/README.md`](simulator/README.md) for all flags and load mode. Start the app with `$env:EVAL_ENABLED = "true"`, then:
```powershell
$env:SIM_ADMIN_EMAIL = "admin@tomato.local"
$env:SIM_ADMIN_PASSWORD = "replace-with-12-to-72-char-password"
java simulator/Simulator.java
```

## Environment Variables (`.env.example`)

See [`.env.example`](.env.example) for the complete annotated list of all 26 variables read by `application.yml` (plus optional `SPRING_DATA_REDIS_URL` for managed `redis://` / `rediss://` hosts):

- **Server & data:** `PORT`, `DB_URL` (`jdbc:postgresql://...`), `DB_USERNAME`, `DB_PASSWORD`, `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `REDIS_SSL`, optional `SPRING_DATA_REDIS_URL`
- **Security & bootstrap:** `JWT_SECRET` (32+ bytes, separate from `WEBHOOK_SECRET`), `WEBHOOK_SECRET`, `ADMIN_EMAIL`, `ADMIN_PASSWORD` (12–72 chars), `EVAL_ENABLED` (keep `false` in production)
- **Presence & surge:** `RIDER_OFFLINE_AFTER_MS` (`60000`), `RIDER_SWEEP_INTERVAL_MS` (`5000`), `SURGE_ENABLED` (`true`)
- **Support AI (optional):** `GEMINI_API_KEY` (blank = rule-based templates), `GEMINI_MODEL` (`gemini-3.5-flash-lite`)
- **Rate limits (Redis Lua token bucket, burst/min, `0` = off):** `RATE_LIMIT_ENABLED`, `RATE_LIMIT_TRUST_FORWARDED_FOR` (`true` only behind a trusted proxy), `RATE_LIMIT_AUTH_PER_MIN` (`10`), `RATE_LIMIT_ORDERS_PER_MIN` (`20`), `RATE_LIMIT_LOCATION_PER_MIN` (`30`), `RATE_LIMIT_SUPPORT_PER_MIN` (`10`), `RATE_LIMIT_TRACK_PER_MIN` (`20`), `RATE_LIMIT_GENERAL_PER_MIN` (`300`)

## Test Logins (Sandbox Demo)

> Never commit personal credentials. Fill in sandbox-only accounts after deploying to Render, or register a fresh customer via `POST /api/auth/register`.

| Role | Email                                            | Password                        | How to get / use |
| :--- |:-------------------------------------------------|:--------------------------------| :--- |
| **Customer (self-service)** | Register any email via `POST /api/auth/register` | Choose 8+ chars                 | Place orders, pay/track, ask `/api/support/ask` |
| **Admin** | *admin@tomato-demo.local*                                               | *+2n9'aG{£c00.<Ds*                              | Onboard restaurants/riders, read `/api/admin/orders`, `/payments`, `/delay-reports`, `/surge` |
| **Restaurant** | *Created via `POST /api/admin/restaurants`*      | *Demo password set on creation* | Starts closed; open store, manage menu, accept/reject/mark ready |
| **Rider** | *Created via `POST /api/admin/riders`*           | *Demo password set on creation* | Starts offline; ping location, accept/decline offers, pickup/deliver |

Quick customer sign-up example:
```bash
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"demo-cust@example.com","password":"StrongDemoPassword123!","name":"Demo Customer","phone":"9999999999","address_text":"Pashan, Pune","lat":18.535,"lng":73.86}'
```

## API Overview & Exact Support Tools

**48 application endpoints across 14 controllers** (plus `GET /` → `/docs` and `GET /actuator/health`), documented interactively at `/docs`:

| Module | Endpoints | Key Guarantees / Error Behavior |
| :--- | :--- | :--- |
| **Auth** | `POST /api/auth/register`, `/login`, `/refresh` | BCrypt; 15m access / 7d refresh; equalized `401` on bad email/password; `409 EMAIL_TAKEN`; `10/min` per IP (`429`); refresh picks up role changes |
| **Customer** | `GET/PUT /api/customers/me`, `GET /api/customers/me/orders` | ID taken only from JWT; address updates apply to future orders only |
| **Restaurant & menu** | `GET /api/restaurants`, `/{id}/menu`, `/me`, `/me/menu`, `/me/orders`; `PUT /me/open`, `/me/menu/{item_id}`; `POST /me/menu`; `DELETE /me/menu/{item_id}` | Closed → `409 RESTAURANT_CLOSED`; hidden item → `400 ITEM_UNAVAILABLE`; soft delete keeps past orders intact; prices snapshotted in `order_items` |
| **Orders** | `POST /api/orders`, `GET /api/orders/{id}`, `POST /api/orders/{id}/status` *(PDF route)*, `/accept`, `/reject`, `/ready`, `/pickup`, `/deliver`, `/cancel` | `Idempotency-Key` replay returns same order (body mismatch → `422`); server-side prices; unpaid accept → `409 PAYMENT_REQUIRED`; locked state updates (`409` on race); someone else's order → `404`; audit row on every transition |
| **Payments** | `POST /api/payments/webhook` *(PDF hook)*, `/{orderId}/initiate`, `/{paymentId}/simulate` *(eval-only)*, `/{paymentId}/refund`; `GET /{paymentId}`, `/{paymentId}/status`, `/order/{orderId}` | Bad HMAC or timestamp >5 min → `401`; duplicate event → `409 DUPLICATE_EVENT`; wrong amount → `422`; double pay or post-cancel → `REFUND_PENDING`; reject of paid order refunds in same DB transaction |
| **Rider location (M3)** | `POST /api/riders/{id}/location` (`202`), `GET /api/riders/me`, `POST /api/riders/me/offline` (`409` while carrying orders) | Single Redis round trip per ping (pos + heartbeat + last known); offline after `60 s` (open offers expire, active deliveries kept); next ping restores `AVAILABLE` |
| **Dispatch & offers (M4)** | `GET /api/riders/{id}/offers` *(PDF hook: `{"offers":[{"offer_id","order_id"}]}`)*, `POST /api/riders/{id}/offers/{offer_id}/accept`, `/decline`, `GET /api/riders/me/orders` | Redis Stream job queued after commit; `3 → 5 → 8 km` search; `30 s` DB-clock TTL (`409 OFFER_EXPIRED`); atomic capacity update + `CHECK` constraint; `5 s × attempts` backoff (cap `30 s`); `10 s` reconciler |
| **Live tracking (M5)** | `POST /api/orders/{id}/track-token`, `GET /api/orders/{id}/track` (SSE) | 60 s order-scoped stream token (`ACCESS` token in URL → `401`); snapshot, `status`, `location`, throttled `eta` (≥30 s delta), `15 s` heartbeat; Redis Pub/Sub across instances |
| **AI support (M7)** | `POST /api/support/ask` | Caller-scoped read-only tools; rule-based templates when no key; optional Gemini phrasing with status guard + automatic fallback on error/timeout |
| **Admin & ops** | `POST /api/admin/restaurants`, `/riders`; `GET /api/admin/orders?status=…&unassigned=true`, `/payments?status=REFUND_PENDING`, `/delay-reports`, `/surge` | Partners start closed/offline; ops views for stuck orders, refund queue, delay causes, and busy cells |
| **Eval & docs** | `POST /api/eval/actors` (`EVAL_ENABLED=true` only), `GET /` → `/docs`, `GET /actuator/health` | Eval endpoints return `401`/`403` (via `denyAll()`) when `EVAL_ENABLED=false` |

**Exact support tool names (4 read-only tools):** `get_order`, `get_order_events`, `get_rider_location`, `get_eta`.

## Feature Status

| Feature | Status | Verification & Notes |
| :--- |:-------| :--- |
| Auth & dual-chain JWT security | Done   | `ACCESS` vs. `STREAM` tokens, BCrypt, equalized login `401`, RBAC + ownership checks |
| Customers, restaurants & soft-delete menus | Done   | `/me` routes matched ahead of `/*`; price snapshots in `order_items` |
| Orders, idempotency & state machine | Done   | Row-locked transitions, audit rows, `OrderStateMachineTest` (`10/10`) |
| Payments & HMAC-SHA256 webhooks | Done   | Separate `WEBHOOK_SECRET`, tolerance/replay/amount checks, `WebhookSignatureVerifierTest` (`15/15`) |
| Rider presence, dispatch & offer races | Done   | Redis Stream + Geo + single-trip pings, `DispatchRaceTest` (`6/6`), `RiderCandidateServiceTest` (`9/9`) |
| Live tracking (SSE + ETA throttle) | Done   | Redis Pub/Sub, `EtaCalculatorTest` (`12/12`), `EtaThrottleTest` (`5/5`), `TrackingRegistryTest` (`6/6`) |
| Delay classifier & reports | Done   | 60 s scan into `delay_reports` across 6 delay reasons, `DelayClassifierTest` (`12/12`) |
| Support assistant & AI status guard | Done   | Exact 4 read-only tools, Gemini via `x-goog-api-key` header, `GeminiSupportAiTest` (`10/10`), `RuleBasedAnswererTest` (`10/10`) |
| Geohash-5 surge (signal only) | Done   | 30 s scan widening start radius (`3 → 5 → 8 km`), `SurgeTest` (`8/8`) |
| Distributed rate limiting | Done   | Atomic Redis Lua token bucket (chosen over adding Bucket4j); fails open if Redis is down; `RateLimitTest` (`8/8`), `RedisTokenBucketTest` (`3/3`), plus live manual `429`/`Retry-After` checks |
| Simulator & load verification | Done   | `sim-20261227-001414`: 200 orders, 100 riders (cap 2), 195 delivered, 5 cancelled, 0 stuck, 0 double assignments, 0 over capacity, 19 timed-out offers (SQL cross-checked), 7/7 idempotent replays, 5/5 SSE streams, 0 `429`s, 0 errors |
| Docker packaging & docs | Done   | Multi-stage Java 25 `Dockerfile` (tested locally: `/actuator/health` `UP`, `/` → `/docs`), `.dockerignore`, `.env.example`, `README.md`, `ARCHITECTURE.md` |
| Cloud deployment (live URL) | Done   | Next step: deploy Postgres + Key Value + Docker service to Render and update the Live Demo URL and sandbox test logins above |

- **Automated tests:** `114 / 114` passing in the full suite prior to deployment packaging (`105` non-Docker unit tests verified after removing stray `src/main/resources/User.java`; run `.\mvnw.cmd clean test` with Docker Desktop running for the full Testcontainers pass).
- **Surge note:** In `sim-20261227-001414`, surge stayed `NORMAL` because 100 riders × capacity 2 provided 200 concurrent slots; lowering rider count or capacity triggers `HIGH` / `SEVERE` cells.

## AI Usage Log

Kept transparent about where AI assisted with unfamiliar tooling, repetitive scripts, and avoiding unnecessary complexity — while core backend design, code review, invariants, and verification remained hands-on:

| Area | How AI Was Used | What I Owned & Verified |
| :--- | :--- | :--- |
| **Docker & cloud deployment** | Helped draft the multi-stage Java 25 `Dockerfile`, `.dockerignore`, `application.yml` env parameterization, and Render setup checklist (since containerization and cloud hosting were newer areas for me) | Built and ran the container locally, tested `/actuator/health`, `/actuator/docs` (`401`), and `/` → `/docs` in incognito, and cleaned up stray files |
| **Architecture & tech choices (avoiding overengineering)** | Used as a sounding board to compare technologies against the brief (modular monolith vs. microservices, Redis Lua token bucket vs. adding Bucket4j, SSE vs. WebSockets, Haversine ETA vs. external routing, optional Gemini + rule fallback vs. LLM-only) | Chose the simplest option meeting each requirement, keeping `pom.xml` lean and PostgreSQL as the single source of truth |
| **Fast PowerShell verification scripts** | Generated copy-paste PowerShell scripts for secret sweeps across Git history, controller/tool audits, masked YAML checks, and quick curl/endpoint smoke checks | Executed every check locally, reviewed findings, removed duplicate `src/main/resources/User.java`, verified exact endpoints and 4 tool names, and confirmed no leaked secrets |
| **Simulator & test scaffolding** | Drafted boilerplate for the standalone JDK `simulator/Simulator.java`, DTOs, and unit test scaffolding | Ran the 200-order/100-rider simulation against the live backend, inspected failures/logs, and cross-checked dispatch invariants with PostgreSQL queries |
| **Documentation drafting** | Helped organize and polish `README.md`, `ARCHITECTURE.md`, and `.env.example` from my module notes and repo audit | Verified every route, error code, timing value, background-job interval, and AI log entry matches the actual codebase |

## More Documentation

- [`ARCHITECTURE.md`](ARCHITECTURE.md) — system diagram, data model, concurrency and SSE flows, Redis key layout, and trade-offs.
- [`simulator/README.md`](simulator/README.md) — simulator parameters, actor logic, and load mode.

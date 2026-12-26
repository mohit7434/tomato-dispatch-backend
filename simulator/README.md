# Tomato simulator

One Java file, no installs beyond the JDK. It drives a running backend the way real users would:
200 customers order, 10 restaurants cook, 100 riders move around Pune and deliver.

## Run

1. Start Postgres and Redis: `docker compose up -d`
2. Start the app with the eval hook on (PowerShell):
   ```powershell
   $env:EVAL_ENABLED="true"
   # optional, so the simulator can sample surge:
   $env:ADMIN_EMAIL="admin@tomato.local"; $env:ADMIN_PASSWORD="a-long-admin-password"
   mvn spring-boot:run
   ```
3. In a second window, from the project folder:
   ```powershell
   # optional, the same admin as above:
   $env:SIM_ADMIN_EMAIL="admin@tomato.local"; $env:SIM_ADMIN_PASSWORD="a-long-admin-password"
   java simulator/Simulator.java
   ```

A full run takes about 4 to 6 minutes. Creating 310 accounts takes about 30 s on its own, because
every account gets a BCrypt password. The simulator stops when every order is delivered or cancelled,
or after `SIM_MAX_MINUTES`. Eval tokens last 15 minutes, so keep `SIM_MAX_MINUTES` below that.

## What happens

| Who | What it does |
|---|---|
| Setup | `POST /api/eval/actors` with `"label": "sim-yyyyMMdd-HHmmss"`, so this run's accounts are `eval-sim-…-rider-…@tomato.local` and easy to find. Each restaurant adds 3 menu items. Each customer moves their address 1 to 3.5 km from the centre, so deliveries are real trips. |
| Customers | Place orders spread over 2 minutes, each with an `Idempotency-Key`. About 5% send the same request twice and check they get the same order back. About 3% cancel straight away. The rest pay with a `payment.succeeded` webhook, signed with `WEBHOOK_SECRET`. 5 customers follow their order over SSE. |
| Restaurants | Poll their `PLACED` orders, accept the paid ones, and mark them ready after 15 to 40 s. |
| Riders | Start scattered 0.3 to 2.5 km from the centre and ping every 5 s. They take offers, ride to the restaurant at 10x city speed (20 km/h becomes 200 km/h), pick up, ride to the customer, deliver, then wander. About 10% of riders sometimes ignore an offer but **keep pinging**, so the 30 s offer timeout is exercised and not the 60 s offline sweeper. |
| Admin (optional) | Samples `GET /api/admin/surge` every 10 s for the peak busy cells. All restaurants sit at the centre, so that cell is the one to watch. |

## Reading the report

Every 10 s a progress line shows the pipeline:
`placed → paid → accepted → ready → assigned → picked → delivered`, plus cancelled, 429s and errors.

The summary at the end:

| Line | What a good run shows |
|---|---|
| Completed / Cancelled / Stuck | Stuck is 0. Every order was checked with `GET /api/orders/{id}` as its customer. |
| Idempotent replays | All "same order", none "wrong". |
| Payments | Every webhook accepted. |
| Offers seen / ignored | Ignored offers were left to time out. Each one shows up in the database as an `EXPIRED` offer, and the order went to another rider. |
| Accept conflicts (409) | Usually none. `OFFER_EXPIRED` or `CAPACITY_FULL` are allowed answers, not failures. |
| Time to rider / Placed to delivered | Average and p95, measured by the simulator. |
| Double assignments | **0**. Counted if two riders ever got `200` accepting the same order, or an order's `rider_id` isn't the rider who accepted. |
| Riders over capacity | **0**. Counted if a rider ever had more active orders than their capacity. |
| 429 responses | 0 with the default limits. Any 429 is counted by request type, waited out (`Retry-After`, at most 5 s) and retried up to 3 times. |
| Peak surge cells | The most busy cells seen, and the highest level. |
| Tracking streams | The followed orders reached their final event, and the stream closed. |
| Errors | 0. The first 10 unexpected responses are listed. |

The exit code is 1 if a double assignment or an over-capacity rider was seen, otherwise 0.

The report ends with three SQL queries scoped to this run's riders, which confirm the same results in the
database: orders with two accepted offers (expect 0), riders over capacity or with leaked slots
(expect 0), and how many offers timed out.

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `SIM_BASE_URL` | `http://localhost:8080` | Backend address |
| `SIM_ORDERS` | 200 | Orders, one customer each |
| `SIM_RIDERS` | 100 | Riders |
| `SIM_RESTAURANTS` | 10 | Restaurants |
| `SIM_RIDER_CAPACITY` | 2 | Orders a rider can carry |
| `SIM_ORDER_WINDOW_S` | 120 | Orders are spread over this many seconds |
| `SIM_SPEEDUP` | 10 | Rider movement speed-up. Pings stay every 5 s |
| `SIM_IGNORE_SHARE` | 0.10 | Share of riders who sometimes ignore offers |
| `SIM_IGNORE_CHANCE` | 0.5 | How often those riders ignore an offer |
| `SIM_PREP_MIN_S` / `SIM_PREP_MAX_S` | 15 / 40 | Restaurant prep time |
| `SIM_DUPLICATE_SHARE` | 0.05 | Orders sent twice with the same key |
| `SIM_CANCEL_SHARE` | 0.03 | Orders the customer cancels |
| `SIM_TRACKERS` | 5 | Orders followed over SSE |
| `SIM_MAX_MINUTES` | 10 | Hard stop |
| `SIM_LAT` / `SIM_LNG` | 18.5204 / 73.8567 | Centre (Pune) |
| `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | Must match the app's |
| `SIM_ADMIN_EMAIL` / `SIM_ADMIN_PASSWORD` | empty | Admin login for surge sampling. Empty skips it |

## Load mode and rate limits

The simulator gets its accounts from the eval hook, which is never rate limited, so the per-IP login limit
doesn't apply. Its other traffic stays well under the defaults: a rider makes about 100 requests a minute,
against a limit of 300, and pings 12 times a minute, against a limit of 30.

For bigger runs, raise the limits on the **app** before starting it, for example:

```powershell
$env:RATE_LIMIT_GENERAL_PER_MIN="1000"
$env:RATE_LIMIT_LOCATION_PER_MIN="60"
# or switch the limiter off entirely for a pure load test:
$env:RATE_LIMIT_ENABLED="false"
```

If you run several simulators from one machine with an admin login, all of them share the same IP for the
login limit (10 a minute). Set `RATE_LIMIT_AUTH_PER_MIN` higher if that matters.

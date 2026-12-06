# SeatLock — Load & Concurrency Testing with Locust

Concurrency and load tests for the SeatLock high-concurrency ticket booking backend.

## Prerequisites

| Dependency       | Version      | Purpose                            |
| ---------------- | ------------ | ---------------------------------- |
| Python           | 3.10+        | Runtime                            |
| pip / venv       | (bundled)    | Package management                 |
| Locust           | ≥ 2.29       | Load-test framework                |
| SeatLock backend | Running      | Target at `http://localhost:8080`   |
| MySQL            | 8.x          | Backend database on port 3306      |
| Redis            | 7.x          | Seat-lock store on port 6379       |

The backend **must be running** with at least one event and some seats before
you start a load test. If the database is empty, create test data first (see
[Seed Data](#seed-data) below).

---

## Setup

```bash
# From the project root
cd load-test

# Create a virtual environment (recommended)
python -m venv .venv

# Activate it
# Windows PowerShell:
.\.venv\Scripts\Activate.ps1
# Linux / macOS:
# source .venv/bin/activate

# Install dependencies
pip install -r requirements.txt
```

---

## Environment Configuration & Safe Seat-Pool Strategy

> [!IMPORTANT]
> **Successful confirmations (`POST /api/v1/bookings/{id}/confirm`) permanently consume seats.**
> Confirmed reservations never expire and cannot be cancelled, so repeated `lifecycle_confirm()` runs will permanently move `AVAILABLE` seats to `BOOKED`/`CONFIRMED`. SeatLock load tests **never delete or reset existing user data automatically**.

To keep load tests isolated, repeatable, and safe for existing data, create a **dedicated disposable event and seat pool** and configure the environment variables below before starting Locust:

| Variable | Required For | Purpose |
| -------- | ------------ | ------- |
| `SEATLOCK_CONTENTION_EVENT_ID` | `@tag("contention")` | Target event ID for shared same-seat contention |
| `SEATLOCK_CONTENTION_SEAT_ID` | `@tag("contention")` | Target seat ID (verified to belong to `SEATLOCK_CONTENTION_EVENT_ID`) |
| `SEATLOCK_TEST_EVENT_ID` | `@tag("book")`, `@tag("idempotency")`, `@tag("lifecycle")` | Restricts pool tasks to one dedicated disposable event |
| `SEATLOCK_ALLOW_CONFIRMS` | `@tag("lifecycle")` (`lifecycle_confirm`) | Defaults to `true` only when `SEATLOCK_TEST_EVENT_ID` is set; `false` otherwise |

- If `SEATLOCK_CONTENTION_EVENT_ID` or `SEATLOCK_CONTENTION_SEAT_ID` is missing, mismatched, or not initially `AVAILABLE`, `book_same_seat_contention()` reports an explicit setup error instead of silently falling back to random seats.
- Even when `SEATLOCK_CONTENTION_EVENT_ID` shares the same event as `SEATLOCK_TEST_EVENT_ID`, general pool and confirmation tasks exclude `SEATLOCK_CONTENTION_SEAT_ID` so `lifecycle_confirm()` cannot permanently consume the contention target.
- Non-confirming scenarios (`book_random_seat`, `book_same_seat_contention`, `replay_idempotency_key`, `lifecycle_cancel`) cancel any `PENDING` bookings they create so their seats return to `AVAILABLE`.
- If `SEATLOCK_TEST_EVENT_ID` is unset and `SEATLOCK_ALLOW_CONFIRMS` is not `true`, `lifecycle_confirm()` refuses to run so existing events are not exhausted accidentally. When testing confirmations repeatedly, seed a new disposable event and point `SEATLOCK_TEST_EVENT_ID` at it.

---

## Seed Data (Disposable Load-Test Pool)

Before running load tests, create a dedicated disposable event and generate seats via the API. Example (note the returned `event.id` and first `seat.id` for `SEATLOCK_TEST_EVENT_ID`, `SEATLOCK_CONTENTION_EVENT_ID`, and `SEATLOCK_CONTENTION_SEAT_ID`):

### Bash / cURL
```bash
# 1. Create a disposable load-test event
curl -X POST http://localhost:8080/api/v1/events \
  -H "Content-Type: application/json" \
  -d '{"title":"Load Test Pool (Disposable)","language":"English","location":"Arena","date":"2026-12-31"}'

# 2. Generate seats for that event (example eventId=10, 5 rows x 10 seats = 50 seats)
curl -X POST "http://localhost:8080/api/v1/events/10/seats/generate?rows=5&seatsPerRow=10"

# 3. Configure target pool & contention seat (example seatId=101 in event 10)
export SEATLOCK_TEST_EVENT_ID=10
export SEATLOCK_CONTENTION_EVENT_ID=10
export SEATLOCK_CONTENTION_SEAT_ID=101
```

### Windows PowerShell
```powershell
# 1. Create a disposable load-test event
$evt = Invoke-RestMethod -Method POST -Uri "http://localhost:8080/api/v1/events" `
  -ContentType "application/json" `
  -Body '{"title":"Load Test Pool (Disposable)","language":"English","location":"Arena","date":"2026-12-31"}'

# 2. Generate seats for that disposable event
$seats = Invoke-RestMethod -Method POST -Uri "http://localhost:8080/api/v1/events/$($evt.id)/seats/generate?rows=5&seatsPerRow=10"

# 3. Point Locust at the disposable pool and a single shared contention seat
$env:SEATLOCK_TEST_EVENT_ID = "$($evt.id)"
$env:SEATLOCK_CONTENTION_EVENT_ID = "$($evt.id)"
$env:SEATLOCK_CONTENTION_SEAT_ID = "$($seats[0].id)"
```

---

## Running Load Tests

### Web UI (recommended for interactive exploration)

```bash
locust -f locustfile.py --host http://localhost:8080
```

Open http://localhost:8089 in your browser. Set the number of users and spawn
rate, then start the swarm.

### Headless mode (CI / scripted execution)

```bash
# 50 concurrent users, spawned at 10/s, run for 60 seconds
locust -f locustfile.py \
  --host http://localhost:8080 \
  --headless \
  --users 50 \
  --spawn-rate 10 \
  --run-time 60s \
  --csv results/run1
```

Results are written to `results/run1_stats.csv`, `results/run1_failures.csv`,
etc.

### Run specific scenarios with tags

```bash
# Only browsing (read-only)
locust -f locustfile.py --host http://localhost:8080 --tags browse

# Only booking contention scenarios
locust -f locustfile.py --host http://localhost:8080 --tags contention

# Only idempotency replay verification
locust -f locustfile.py --host http://localhost:8080 --tags idempotency

# Only full lifecycle (create → poll → confirm/cancel)
locust -f locustfile.py --host http://localhost:8080 --tags lifecycle
```

---

## Test Scenarios & Concurrency Verification

### 1. Browse Events & Seats (`@tag("browse")`)

| Task         | Endpoint                          | Method | Weight |
| ------------ | --------------------------------- | ------ | ------ |
| List events  | `GET /api/v1/events`              | GET    | 5      |
| View seats   | `GET /api/v1/events/{id}/seats`   | GET    | 3      |

**Expected Outcome:**
All requests return HTTP 200. Response times remain low (< 50 ms p95) as these
are read-only queries.

### 2. Concurrent Attempts to Book Different Seats (`@tag("book", "concurrency")`)

| Task              | Endpoint                | Method | Weight |
| ----------------- | ----------------------- | ------ | ------ |
| Book random seat  | `POST /api/v1/bookings` | POST   | 4      |

Each user picks a random seat from `SEATLOCK_TEST_EVENT_ID` (or discovered events if unset) with a unique UUID v4 idempotency key.
- **200 OK**: Booking created (`PENDING`). The winner immediately cancels the booking (`DELETE /api/v1/bookings/{id}`) so general concurrency runs do not exhaust the seat pool.
- **409 Conflict**: Seat was concurrently booked/locked by another user (expected concurrency outcome).

### 3. Genuine Same-Seat Contention (`@tag("contention")`)

| Task           | Endpoint                | Method | Weight |
| -------------- | ----------------------- | ------ | ------ |
| Race same seat | `POST /api/v1/bookings` | POST   | 3      |

All users target the exact configured `(SEATLOCK_CONTENTION_EVENT_ID, SEATLOCK_CONTENTION_SEAT_ID)` pair using distinct idempotency keys:
- **Setup Validation:** Verifies both environment variables are valid positive integers, the target seat belongs to the target event, and the seat starts with status `AVAILABLE`. Fails explicitly with a setup error if unconfigured or already booked.
- **Pool Isolation:** Pool booking/confirmation tasks automatically exclude `SEATLOCK_CONTENTION_SEAT_ID` so confirmations never permanently consume the shared contention seat.
- **Expected Outcome:** Only **one** concurrent user acquires the Redis lock and DB row lock (`200 OK`, status `PENDING`), tracked in `[CONTENTION SUMMARY]`. All competing attempts receive **`409 CONFLICT`**.
- **Safe Release:** The winner immediately cancels its booking via `DELETE /api/v1/bookings/{id}` (verifying HTTP 200 cleanup) so subsequent contention waves race cleanly without stranded `PENDING` rows.

### 4. Idempotency Key Replay (`@tag("idempotency")`)

| Step               | Endpoint                | Method | Expected Status |
| ------------------ | ----------------------- | ------ | --------------- |
| 1st request        | `POST /api/v1/bookings` | POST   | 200 OK          |
| 2nd request (same) | `POST /api/v1/bookings` | POST   | 200 OK          |

Sends the exact same payload (`seatId`, `eventId`, `idempotencyKey`) twice in immediate succession on an available seat:
- **Verification:** Asserts `b1["id"] == b2["id"]` and matching idempotency keys. If IDs differ,
  the test marks the request as an explicit idempotency failure.
- **Cleanup:** Cancels the booking afterwards to release the seat and avoid leaving unneeded
  `PENDING` records.

### 5. Full Booking Lifecycle (`@tag("lifecycle")`)

| Step    | Endpoint                              | Method | Expected Status |
| ------- | ------------------------------------- | ------ | --------------- |
| Create  | `POST /api/v1/bookings`               | POST   | 200 or 409      |
| Poll    | `GET  /api/v1/bookings/{id}`          | GET    | 200             |
| Confirm | `POST /api/v1/bookings/{id}/confirm`  | POST   | 200 (400/409 = failure) |
| Cancel  | `DELETE /api/v1/bookings/{id}`        | DELETE | 200             |

Exercises the full customer journey from reservation to status polling to confirmation (`lifecycle_confirm`) or cancellation (`lifecycle_cancel`):
- **Strict Confirmation Reporting:** In `lifecycle_confirm()`, `409` on initial `POST /api/v1/bookings` is counted as an expected create conflict, whereas HTTP `400` or `409` on `POST /api/v1/bookings/{id}/confirm` is explicitly marked as a confirmation failure.
- **Safe Cleanup:** When `lifecycle_confirm()` fails to confirm a booking, defensive cleanup inspects the booking status and cancels any remaining `PENDING` reservation (explicitly failing if cleanup `DELETE` fails).
- **Pool Protection:** Because successful confirmations permanently consume seats, `lifecycle_confirm()` requires a dedicated `SEATLOCK_TEST_EVENT_ID` pool (or explicit `SEATLOCK_ALLOW_CONFIRMS=true`). `lifecycle_cancel()` is non-destructive and releases seats back to `AVAILABLE`.

---

## Verified Test Results — Dedicated Same-Seat Contention (Phase 4.2)

### Test Configuration

- **Users:** 50
- **Spawn rate:** 50 users/second
- **Runtime:** 30 seconds
- **Graceful shutdown:** 10 seconds (`--stop-timeout 10`)
- **Event ID:** 11 (`"Load Test Pool (Phase 4 Disposable)"`)
- **Contention seat ID:** 43 (`A1`)

```powershell
cd load-test
$env:NO_PROXY = "localhost,127.0.0.1"
$env:SEATLOCK_TEST_EVENT_ID = "11"
$env:SEATLOCK_CONTENTION_EVENT_ID = "11"
$env:SEATLOCK_CONTENTION_SEAT_ID = "43"

.\.venv\Scripts\locust.exe -f locustfile.py `
  --host http://localhost:8080 `
  --headless `
  --tags contention `
  --users 50 `
  --spawn-rate 50 `
  --run-time 30s `
  --stop-timeout 10 `
  --csv results/contention_run1
```

*(Setting `NO_PROXY=localhost,127.0.0.1` bypasses local proxy environment variables that can otherwise intercept `localhost` calls.)*

### Observed Metrics (`results/contention_run1_*`)

| Metric | Value |
| ------ | ----- |
| **Total HTTP requests (CSV)** | **1,608** (`1,104` `POST` + `504` `DELETE`) |
| **HTTP failures / Exceptions** | **0** (`0.0 Failures/s`) |
| **Aggregated throughput** | **57.15 requests/second** |
| **Average response time** | **28.51 ms** (`POST`: `30.99 ms`, `DELETE`: `23.08 ms`) |
| **Median response time (P50)** | **23 ms** |
| **P95 response time** | **46 ms** |
| **P99 response time** | **180 ms** |
| **Maximum response time** | **282.46 ms** |
| **CSV-recorded win-and-cancel cycles** | **504** |
| **Additional graceful-shutdown win-and-cancel cycles** | **12** (completed during `--stop-timeout 10` drain) |
| **Total DB booking-and-cancellation cycles** | **516** |
| **Expected HTTP 409 conflicts (CSV)** | **600** (`1,104 POST - 504 wins`) |
| **Cleanup failures** | **0** |
| **Pending bookings after test** | **0** |
| **Final Seat 43 status** | **`AVAILABLE`** (Redis `seat:lock:43` does not exist) |

### Key Consistency & Architectural Observations

- **CSV vs Graceful-Shutdown Cycle Count (`504` vs `516`):** `contention_run1_stats.csv` recorded `504` successful `POST` wins and `504` `[contention-release]` `DELETE` calls up to the 30-second runtime cutoff (`13:55:33`). During the `--stop-timeout 10` graceful drain window (`13:55:34.02`–`13:55:34.62`), `12` additional in-flight contention cycles (`bookings.id` `977–988`) completed both creation and cancellation in MySQL, totaling `516` clean `CANCELLED` cycles and leaving `0` stranded `PENDING` bookings.
- **HTTP 409 Responses Are Expected Contention Outcomes:** All `600` HTTP `409 Conflict` responses among the CSV-recorded attempts represent losing racers properly rejected by Redis (`acquireLock`) or MySQL (`SELECT ... FOR UPDATE` seat status checks) while another user held Seat `43`.
- **Why Redis Lock Keys Expire While Confirmed Seats Remain `BOOKED` in MySQL:**
  `SeatLockService.acquireLock()` sets `seat:lock:{seatId}` in Redis with a fixed 10-minute (`600`-second) TTL (`LOCK_TTL_MINUTES = 10L`), matching the temporary `PENDING` hold window. When `BookingService.confirmBooking()` transitions a booking to `CONFIRMED`, MySQL persists `seat.status = "BOOKED"` and `booking.status = "CONFIRMED"` without extending or removing the ephemeral Redis key. Once 10 minutes elapse (as observed between `run1` at `13:41` and `contention_run1` verification at `13:56`, where `seat:lock:*` keys dropped to `0`), Redis naturally evicts expired keys via TTL while MySQL remains the durable source of truth: any subsequent booking or lock attempt acquires `FOR UPDATE` on the seat row, reads `status = "BOOKED"`, and safely rejects with `HTTP 409`.
- **Scope & Limitations:** These measurements validate correctness, mutual exclusion, and zero stranded reservations on a single local Windows machine running Spring Boot, MySQL 8, and Redis 7 under 50 concurrent Locust users (`between(0.5, 2.0)` think-time) for 30 seconds; they do **not** establish unlimited scalability or multi-node production capacity.

---

## Directory Structure

```
seatlock/
├── load-test/
│   ├── locustfile.py        # All Locust user classes, scenarios, and assertions
│   ├── requirements.txt     # Python dependencies (locust)
│   └── README.md            # Setup, execution, and scenario guide
├── .gitignore               # Root gitignore configured to ignore .venv/ and results/
```

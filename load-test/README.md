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

Exercises the full customer journey from reservation to status polling to confirmation/cancellation:
- **No Stranded Reservations:** Wrapped with defensive cleanup (`try...finally`) so that any
  interrupted or failed scenario cancels the unconfirmed booking, ensuring zero orphan
  `PENDING` bookings in the database.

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

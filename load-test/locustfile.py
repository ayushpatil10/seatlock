"""
SeatLock — Locust Load-Testing Suite
=====================================

Simulates concurrent users browsing events, racing to book random or shared seats,
verifying idempotency-key deduplication, and exercising booking lifecycles.

Environment Variables:
- SEATLOCK_CONTENTION_EVENT_ID:
    Required for same-seat contention (`book_same_seat_contention`). Event ID of
    the shared target seat.
- SEATLOCK_CONTENTION_SEAT_ID:
    Required for same-seat contention (`book_same_seat_contention`). Seat ID that
    belongs to SEATLOCK_CONTENTION_EVENT_ID; all users race on this exact seat.
- SEATLOCK_TEST_EVENT_ID:
    Optional dedicated disposable event ID for repeatable pool tests
    (`book_random_seat`, `replay_idempotency_key`, `lifecycle_confirm`,
    `lifecycle_cancel`). Prevents touching existing user/dev events.
- SEATLOCK_ALLOW_CONFIRMS:
    Optional boolean ("true"/"false"). Controls whether `lifecycle_confirm()`
    permanently confirms seats. Defaults to enabled ONLY when
    SEATLOCK_TEST_EVENT_ID is set, and disabled otherwise to protect existing
    events from accidental seat-pool exhaustion.

Target: http://localhost:8080 (Spring Boot backend)
"""

from __future__ import annotations

import contextlib
import os
import random
import threading
import uuid
from typing import Any

from locust import HttpUser, between, events, tag, task


# ---------------------------------------------------------------------------
# Environment & Validation Helpers
# ---------------------------------------------------------------------------

def _uuid() -> str:
    """Generate a unique UUID v4 idempotency key."""
    return str(uuid.uuid4())


def parse_positive_int_env(name: str) -> tuple[int | None, str | None]:
    """Parse an optional positive-integer environment variable cleanly."""
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return None, None
    try:
        value = int(raw.strip())
    except ValueError:
        return None, f"{name}={raw!r} is not a valid integer"
    if value <= 0:
        return None, f"{name}={value} must be a positive integer"
    return value, None


def parse_bool_env(name: str) -> tuple[bool | None, str | None]:
    """Parse an optional boolean environment variable cleanly."""
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return None, None
    normalized = raw.strip().lower()
    if normalized in ("true", "1", "yes", "on"):
        return True, None
    if normalized in ("false", "0", "no", "off"):
        return False, None
    return None, f"{name}={raw!r} must be true/false"


def validate_contention_target(
    event_id: int | None,
    event_err: str | None,
    seat_id: int | None,
    seat_err: str | None,
    seats_by_event: dict[int, list[dict[str, Any]]],
) -> str | None:
    """
    Validate that a shared same-seat contention target is explicitly configured
    and that SEATLOCK_CONTENTION_SEAT_ID belongs to SEATLOCK_CONTENTION_EVENT_ID.
    Returns an explanatory setup error string, or None when valid.
    """
    errors = [err for err in (event_err, seat_err) if err]
    if errors:
        return "; ".join(errors)

    if event_id is None or seat_id is None:
        return (
            "Same-seat contention target is not configured. Set both "
            "SEATLOCK_CONTENTION_EVENT_ID and SEATLOCK_CONTENTION_SEAT_ID to run "
            "genuine same-seat contention tests."
        )

    seats = seats_by_event.get(event_id)
    if seats is None:
        return (
            f"SEATLOCK_CONTENTION_EVENT_ID={event_id} was not found in the backend "
            "or its seats could not be loaded."
        )

    matching = [s for s in seats if s.get("id") == seat_id]
    if not matching:
        return (
            f"SEATLOCK_CONTENTION_SEAT_ID={seat_id} does not belong to "
            f"SEATLOCK_CONTENTION_EVENT_ID={event_id}."
        )

    seat_event_id = matching[0].get("eventId")
    if seat_event_id is not None and seat_event_id != event_id:
        return (
            f"Seat {seat_id} reports eventId={seat_event_id}, which does not match "
            f"SEATLOCK_CONTENTION_EVENT_ID={event_id}."
        )

    seat_status = matching[0].get("status")
    if seat_status != "AVAILABLE":
        return (
            f"SEATLOCK_CONTENTION_SEAT_ID={seat_id} must initially have status 'AVAILABLE' "
            f"(found status={seat_status!r}); choose an available seat or seed a fresh pool."
        )

    return None


def resolve_pool_config(
    discovered_event_ids: list[int],
    seats_by_event: dict[int, list[dict[str, Any]]],
    test_event_id: int | None,
    test_event_err: str | None,
    allow_confirms_flag: bool | None,
    allow_confirms_err: str | None,
) -> tuple[list[int], bool, str | None, list[str]]:
    """
    Resolve which events booking/lifecycle scenarios may target and whether
    permanent confirmations (`CONFIRMED`) are enabled.
    """
    warnings: list[str] = []
    if test_event_err:
        return [], False, test_event_err, warnings
    if allow_confirms_err:
        return [], False, allow_confirms_err, warnings

    if test_event_id is not None:
        if test_event_id not in seats_by_event:
            return (
                [],
                False,
                f"SEATLOCK_TEST_EVENT_ID={test_event_id} was not found in the backend.",
                warnings,
            )
        pool_event_ids = [test_event_id]
        allow_confirms = True if allow_confirms_flag is None else allow_confirms_flag
        if allow_confirms:
            warnings.append(
                f"Confirmation scenarios permanently consume AVAILABLE seats in "
                f"disposable event {test_event_id}. SeatLock never deletes or resets "
                f"existing data automatically."
            )
    else:
        pool_event_ids = list(discovered_event_ids)
        allow_confirms = bool(allow_confirms_flag)
        if allow_confirms:
            warnings.append(
                "SEATLOCK_ALLOW_CONFIRMS=true without SEATLOCK_TEST_EVENT_ID: "
                "lifecycle_confirm() WILL permanently consume seats across existing "
                "events! Use SEATLOCK_TEST_EVENT_ID with a dedicated disposable event "
                "for safe repeatable runs."
            )
        else:
            warnings.append(
                "SEATLOCK_TEST_EVENT_ID is not set: lifecycle_confirm() is disabled to "
                "prevent permanently exhausting seats in existing events. Set "
                "SEATLOCK_TEST_EVENT_ID=<disposable_event_id> to exercise confirmations safely."
            )

    total = sum(len(seats_by_event.get(eid, [])) for eid in pool_event_ids)
    available = sum(
        1
        for eid in pool_event_ids
        for seat in seats_by_event.get(eid, [])
        if seat.get("status") == "AVAILABLE"
    )
    if pool_event_ids and available == 0:
        warnings.append(
            f"Pool event(s) {pool_event_ids} have 0 AVAILABLE seats (out of {total}). "
            "Seed a fresh disposable event/seat pool before running seat-consuming tests."
        )

    return pool_event_ids, allow_confirms, None, warnings


# ---------------------------------------------------------------------------
# Thread-safe Shared State & Metrics
# ---------------------------------------------------------------------------

class SharedData:
    """Thread-safe container for discovered metadata, contention config, and metrics."""

    def __init__(self):
        self.all_event_ids: list[int] = []
        self.pool_event_ids: list[int] = []
        self.seats_by_event: dict[int, list[dict[str, Any]]] = {}
        self.contention_event_id: int | None = None
        self.contention_seat_id: int | None = None
        self.contention_error: str | None = (
            "Same-seat contention target has not been initialized yet."
        )
        self.pool_error: str | None = None
        self.init_error: str | None = None
        self.allow_confirms: bool = False
        self.confirm_pool_exhausted: bool = False
        self.initialized: bool = False
        self.ready: bool = False
        self._lock = threading.Lock()
        self._init_lock = threading.Lock()
        self._logged_warnings: set[str] = set()

        # Contention & lifecycle observability counters
        self.contention_wins: int = 0
        self.contention_conflicts: int = 0
        self.contention_unexpected_errors: int = 0
        self.cleanup_failures: int = 0
        self.lifecycle_create_conflicts: int = 0
        self.lifecycle_confirm_successes: int = 0
        self.lifecycle_confirm_failures: int = 0
        self.active_pending_holds: int = 0

    def update(
        self,
        all_event_ids: list[int],
        pool_event_ids: list[int],
        seats_by_event: dict[int, list[dict[str, Any]]],
        contention_event_id: int | None,
        contention_seat_id: int | None,
        contention_error: str | None,
        pool_error: str | None,
        allow_confirms: bool,
    ):
        with self._lock:
            self.all_event_ids = all_event_ids
            self.pool_event_ids = pool_event_ids
            self.seats_by_event = seats_by_event
            self.contention_event_id = contention_event_id
            self.contention_seat_id = contention_seat_id
            self.contention_error = contention_error
            self.pool_error = pool_error
            self.init_error = None
            self.allow_confirms = allow_confirms
            self.confirm_pool_exhausted = False
            self.initialized = True
            self.ready = True

    def mark_init_failed(self, error_message: str):
        """Record a terminal setup failure so users do not hammer backend setup endpoints."""
        with self._lock:
            self.init_error = error_message
            self.contention_error = error_message
            self.pool_error = error_message
            self.allow_confirms = False
            self.initialized = True
            self.ready = False

    def ensure_initialized(self, initializer) -> None:
        """Run setup initialization at most once across concurrent greenlets/threads."""
        if self.initialized:
            return
        with self._init_lock:
            if self.initialized:
                return
            try:
                initializer()
            except Exception as exc:
                msg = f"Unexpected backend initialization error: {exc}"
                print(f"[SETUP ERROR] {msg}")
                self.mark_init_failed(msg)

    def mark_confirm_pool_exhausted(self) -> bool:
        """
        Disable further lifecycle_confirm() attempts once all disposable pool seats are
        consumed. Returns True only on the initial transition to exhausted.
        """
        with self._lock:
            if self.confirm_pool_exhausted:
                return False
            self.confirm_pool_exhausted = True
            self.allow_confirms = False
            return True

    def log_once(self, key: str, message: str):
        with self._lock:
            if key not in self._logged_warnings:
                self._logged_warnings.add(key)
                print(message)

    def incr(self, field_name: str):
        with self._lock:
            setattr(self, field_name, getattr(self, field_name) + 1)

    @contextlib.contextmanager
    def pending_hold_scope(self):
        """Track in-flight reversible/unresolved booking flows so confirm pool exhaustion is never premature."""
        with self._lock:
            self.active_pending_holds += 1
        try:
            yield
        finally:
            with self._lock:
                self.active_pending_holds = max(0, self.active_pending_holds - 1)

    def has_active_pending_holds(self) -> bool:
        with self._lock:
            return self.active_pending_holds > 0

    def snapshot_metrics(self) -> dict[str, Any]:
        with self._lock:
            return {
                "contention_wins": self.contention_wins,
                "contention_conflicts": self.contention_conflicts,
                "contention_unexpected_errors": self.contention_unexpected_errors,
                "cleanup_failures": self.cleanup_failures,
                "lifecycle_create_conflicts": self.lifecycle_create_conflicts,
                "lifecycle_confirm_successes": self.lifecycle_confirm_successes,
                "lifecycle_confirm_failures": self.lifecycle_confirm_failures,
                "confirm_pool_exhausted": self.confirm_pool_exhausted,
            }


shared = SharedData()


def _configure_shared_state(
    event_list: list[dict[str, Any]],
    seats_by_event: dict[int, list[dict[str, Any]]],
):
    all_event_ids = [e["id"] for e in event_list]

    c_event_id, c_event_err = parse_positive_int_env("SEATLOCK_CONTENTION_EVENT_ID")
    c_seat_id, c_seat_err = parse_positive_int_env("SEATLOCK_CONTENTION_SEAT_ID")
    contention_error = validate_contention_target(
        c_event_id, c_event_err, c_seat_id, c_seat_err, seats_by_event
    )

    test_event_id, test_event_err = parse_positive_int_env("SEATLOCK_TEST_EVENT_ID")
    allow_confirms_flag, allow_confirms_err = parse_bool_env("SEATLOCK_ALLOW_CONFIRMS")
    pool_event_ids, allow_confirms, pool_error, warnings = resolve_pool_config(
        all_event_ids,
        seats_by_event,
        test_event_id,
        test_event_err,
        allow_confirms_flag,
        allow_confirms_err,
    )

    shared.update(
        all_event_ids=all_event_ids,
        pool_event_ids=pool_event_ids,
        seats_by_event=seats_by_event,
        contention_event_id=c_event_id,
        contention_seat_id=c_seat_id,
        contention_error=contention_error,
        pool_error=pool_error,
        allow_confirms=allow_confirms,
    )

    total_seats = sum(len(s) for s in seats_by_event.values())
    print(f"[SETUP] Discovered {len(all_event_ids)} event(s) and {total_seats} seat(s).")
    if contention_error:
        print(f"[SETUP ERROR] {contention_error}")
    else:
        print(
            f"[SETUP] Same-seat contention target: eventId={c_event_id}, seatId={c_seat_id}"
        )
    if pool_error:
        print(f"[SETUP ERROR] {pool_error}")
    for warning in warnings:
        print(f"[POOL WARNING] {warning}")


def _populate_shared_data(base_url: str):
    """Fetch events and seats from the backend and populate SharedData safely once."""
    import requests as _req

    def _run():
        try:
            resp = _req.get(f"{base_url}/api/v1/events", timeout=10)
            if resp.status_code != 200:
                msg = f"Could not fetch events during setup: HTTP {resp.status_code}"
                print(f"[SETUP ERROR] {msg}")
                shared.mark_init_failed(msg)
                return
            event_list = resp.json()
        except Exception as exc:
            msg = f"Failed to connect to backend at {base_url}: {exc}"
            print(f"[SETUP ERROR] {msg}")
            shared.mark_init_failed(msg)
            return

        if not event_list:
            print("[SETUP ERROR] No events found in database. Seed disposable test data first.")
            _configure_shared_state([], {})
            return

        seats_by_event: dict[int, list[dict[str, Any]]] = {}
        for event in event_list:
            eid = event["id"]
            try:
                seat_resp = _req.get(f"{base_url}/api/v1/events/{eid}/seats", timeout=10)
                if seat_resp.status_code == 200:
                    seats_by_event[eid] = seat_resp.json()
                else:
                    print(
                        f"[SETUP WARNING] Failed to fetch seats for event {eid}: "
                        f"HTTP {seat_resp.status_code}"
                    )
            except Exception as exc:
                print(f"[SETUP WARNING] Failed to fetch seats for event {eid}: {exc}")

        _configure_shared_state(event_list, seats_by_event)

    shared.ensure_initialized(_run)


@events.test_start.add_listener
def on_test_start(environment, **_kwargs):
    """Discover events/seats and validate contention + disposable pool configuration."""
    try:
        from locust.runners import WorkerRunner

        if isinstance(environment.runner, WorkerRunner):
            return
    except ImportError:
        pass

    base = environment.host or "http://localhost:8080"
    _populate_shared_data(base)


@events.quitting.add_listener
def on_quitting(_environment, **_kwargs):
    """Print measurable contention and lifecycle confirmation/cleanup summaries."""
    metrics = shared.snapshot_metrics()
    total_contention = (
        metrics["contention_wins"]
        + metrics["contention_conflicts"]
        + metrics["contention_unexpected_errors"]
    )
    print(
        "[CONTENTION SUMMARY] "
        f"attempts={total_contention}, "
        f"wins(200)={metrics['contention_wins']}, "
        f"conflicts(409)={metrics['contention_conflicts']}, "
        f"unexpected_errors={metrics['contention_unexpected_errors']}, "
        f"cleanup_failures={metrics['cleanup_failures']}"
    )
    print(
        "[LIFECYCLE SUMMARY] "
        f"create_conflicts(409)={metrics['lifecycle_create_conflicts']}, "
        f"confirm_successes={metrics['lifecycle_confirm_successes']}, "
        f"confirm_failures={metrics['lifecycle_confirm_failures']}, "
        f"cleanup_failures={metrics['cleanup_failures']}, "
        f"confirm_pool_exhausted={metrics['confirm_pool_exhausted']}"
    )


# ---------------------------------------------------------------------------
# Locust User
# ---------------------------------------------------------------------------

class SeatLockUser(HttpUser):
    """
    Simulates concurrent SeatLock clients across browsing, random-seat booking,
    shared same-seat contention, idempotency replay, and full lifecycle flows.
    """

    wait_time = between(0.5, 2.0)
    host = "http://localhost:8080"

    def on_start(self):
        """Ensure shared state is initialized once (thread/greenlet-safe on workers)."""
        def _init_via_client():
            try:
                with self.client.get(
                    "/api/v1/events",
                    name="/api/v1/events [setup]",
                    timeout=10,
                    catch_response=True,
                ) as resp:
                    if resp.status_code != 200:
                        msg = f"Could not fetch events during worker setup: HTTP {resp.status_code}"
                        resp.failure(msg)
                        shared.mark_init_failed(msg)
                        print(f"[SETUP ERROR] {msg}")
                        return
                    resp.success()
                    event_list = resp.json()
            except Exception as exc:
                msg = f"Failed to initialize worker shared state: {exc}"
                shared.mark_init_failed(msg)
                print(f"[SETUP ERROR] {msg}")
                return

            if not event_list:
                print("[SETUP ERROR] No events found in database. Seed disposable test data first.")
                _configure_shared_state([], {})
                return

            seats_map: dict[int, list[dict[str, Any]]] = {}
            for event in event_list:
                eid = event["id"]
                try:
                    with self.client.get(
                        f"/api/v1/events/{eid}/seats",
                        name="/api/v1/events/[id]/seats [setup]",
                        timeout=10,
                        catch_response=True,
                    ) as s_resp:
                        if s_resp.status_code == 200:
                            s_resp.success()
                            seats_map[eid] = s_resp.json()
                        else:
                            s_resp.failure(
                                f"Worker seat lookup failed for event {eid}: HTTP {s_resp.status_code}"
                            )
                except Exception as exc:
                    print(f"[SETUP WARNING] Worker failed to fetch seats for event {eid}: {exc}")

            _configure_shared_state(event_list, seats_map)

        shared.ensure_initialized(_init_via_client)

    # ------------------------------------------------------------------
    # Internal Helpers
    # ------------------------------------------------------------------

    def _fire_setup_failure(self, name: str, message: str):
        """Record a visible Locust failure event instead of silently skipping."""
        shared.log_once(name, f"[SETUP ERROR] {message}")
        env = getattr(self, "environment", None)
        if env is not None:
            env.events.request.fire(
                request_type="CONFIG",
                name=name,
                response_time=0,
                response_length=0,
                exception=RuntimeError(message),
            )

    def _lookup_pool_seat(self, event_id: int) -> tuple[dict[str, Any] | None, str]:
        """
        Inspect live seats for an event and classify availability separately from
        API/network errors and transient LOCKED/PENDING holds.
        Returns (seat, state) where state is one of:
        'AVAILABLE', 'TRANSIENTLY_UNAVAILABLE', 'EXHAUSTED', or 'API_ERROR'.
        """
        try:
            with self.client.get(
                f"/api/v1/events/{event_id}/seats",
                name="/api/v1/events/[id]/seats [check-available]",
                timeout=10,
                catch_response=True,
            ) as resp:
                if resp.status_code != 200:
                    resp.failure(f"Seat lookup failed ({resp.status_code}): {resp.text}")
                    return None, "API_ERROR"
                seats = resp.json()
                resp.success()
        except Exception as exc:
            env = getattr(self, "environment", None)
            if env is not None:
                env.events.request.fire(
                    request_type="GET",
                    name="/api/v1/events/[id]/seats [check-available]",
                    response_time=0,
                    response_length=0,
                    exception=exc,
                )
            return None, "API_ERROR"

        eligible = [
            s
            for s in seats
            if shared.contention_seat_id is None or s.get("id") != shared.contention_seat_id
        ]
        avail = [s for s in eligible if s.get("status") == "AVAILABLE"]
        if avail:
            return random.choice(avail), "AVAILABLE"

        has_transient = shared.has_active_pending_holds() or any(
            s.get("status") in ("PENDING", "LOCKED") for s in eligible
        )
        if has_transient:
            return None, "TRANSIENTLY_UNAVAILABLE"

        return None, "EXHAUSTED"

    def _get_available_seat(self, event_id: int) -> dict[str, Any] | None:
        """
        Fetch live seats for an event and pick a currently AVAILABLE seat,
        excluding any configured shared contention target seat so pool tasks
        cannot permanently consume or interfere with it.
        """
        seat, _ = self._lookup_pool_seat(event_id)
        return seat

    def _cancel_booking_safely(self, booking_id: Any, metric_name: str) -> bool:
        """Cancel a PENDING booking during cleanup and explicitly report any failure."""
        if not booking_id:
            return False
        with self.client.delete(
            f"/api/v1/bookings/{booking_id}",
            name=metric_name,
            catch_response=True,
        ) as resp:
            if resp.status_code == 200:
                resp.success()
                return True
            shared.incr("cleanup_failures")
            resp.failure(
                f"Cleanup cancel failed for booking {booking_id}: "
                f"{resp.status_code} - {resp.text}"
            )
            return False

    def _cleanup_booking_if_pending(self, booking_id: Any) -> bool:
        """
        Check booking status via GET and attempt defensive DELETE cleanup only
        when the booking is still PENDING. Counts each cleanup failure at most once.
        """
        if not booking_id:
            return False
        with self.client.get(
            f"/api/v1/bookings/{booking_id}",
            name="/api/v1/bookings/[id] [cleanup-check]",
            catch_response=True,
        ) as check_resp:
            if check_resp.status_code != 200:
                shared.incr("cleanup_failures")
                check_resp.failure(
                    f"Cleanup status check failed for booking {booking_id}: "
                    f"{check_resp.status_code} - {check_resp.text}"
                )
                return False
            check_resp.success()
            current_status = check_resp.json().get("status")
            if current_status != "PENDING":
                return False

        return self._cancel_booking_safely(
            booking_id, "/api/v1/bookings/[id] [lifecycle-cleanup]"
        )

    # ------------------------------------------------------------------
    # Scenario 1: Fetching Events & Seats
    # ------------------------------------------------------------------

    @tag("browse")
    @task(5)
    def list_events(self):
        """GET /api/v1/events — read-heavy event discovery."""
        with self.client.get(
            "/api/v1/events",
            name="/api/v1/events",
            catch_response=True,
        ) as resp:
            if resp.status_code == 200:
                resp.success()
            else:
                resp.failure(f"Unexpected status: {resp.status_code}")

    @tag("browse")
    @task(3)
    def view_seats(self):
        """GET /api/v1/events/{eventId}/seats — inspect seat availability."""
        event_pool = shared.pool_event_ids or shared.all_event_ids
        if not event_pool:
            return
        eid = random.choice(event_pool)
        with self.client.get(
            f"/api/v1/events/{eid}/seats",
            name="/api/v1/events/[id]/seats",
            catch_response=True,
        ) as resp:
            if resp.status_code == 200:
                resp.success()
            else:
                resp.failure(f"Unexpected status: {resp.status_code}")

    # ------------------------------------------------------------------
    # Scenario 2: Concurrent Attempts to Book Different Seats (Non-Destructive)
    # ------------------------------------------------------------------

    @tag("book", "concurrency")
    @task(4)
    def book_random_seat(self):
        """
        POST /api/v1/bookings targeting the configured disposable pool (or discovered
        events). Always cancels winning bookings so concurrency load tests remain
        repeatable and never permanently consume seats.
        """
        if shared.pool_error:
            self._fire_setup_failure("random-seat [setup-error]", shared.pool_error)
            return
        if not shared.pool_event_ids:
            return

        eid = random.choice(shared.pool_event_ids)
        seats = [
            s
            for s in (shared.seats_by_event.get(eid) or [])
            if shared.contention_seat_id is None or s.get("id") != shared.contention_seat_id
        ]
        if not seats:
            return

        seat = random.choice(seats)
        payload = {
            "seatId": seat["id"],
            "eventId": eid,
            "idempotencyKey": _uuid(),
        }

        booking_id = None
        with shared.pending_hold_scope():
            try:
                with self.client.post(
                    "/api/v1/bookings",
                    json=payload,
                    name="/api/v1/bookings [random-seat]",
                    catch_response=True,
                ) as resp:
                    if resp.status_code == 200:
                        resp.success()
                        booking_id = resp.json().get("id")
                    elif resp.status_code == 409:
                        resp.success()
                    else:
                        resp.failure(f"Unexpected status: {resp.status_code} - {resp.text}")
            finally:
                if booking_id:
                    self._cancel_booking_safely(
                        booking_id, "/api/v1/bookings/[id] [random-seat-release]"
                    )

    # ------------------------------------------------------------------
    # Scenario 3: Genuine Same-Seat Contention
    # ------------------------------------------------------------------

    @tag("book", "concurrency", "contention")
    @task(3)
    def book_same_seat_contention(self):
        """
        Genuine high-contention scenario: ALL concurrent users target the exact same
        (SEATLOCK_CONTENTION_EVENT_ID, SEATLOCK_CONTENTION_SEAT_ID) with distinct
        idempotency keys.
        - Fails explicitly via setup error if contention target is not configured.
        - Winner (HTTP 200) cancels immediately in try/finally to release Redis + DB locks.
        - Losing racers (HTTP 409) are recorded as expected contention conflicts.
        """
        if shared.contention_error:
            self._fire_setup_failure("same-seat-contention [setup-error]", shared.contention_error)
            return

        eid = shared.contention_event_id
        seat_id = shared.contention_seat_id
        if eid is None or seat_id is None:
            self._fire_setup_failure(
                "same-seat-contention [setup-error]",
                "SEATLOCK_CONTENTION_EVENT_ID and SEATLOCK_CONTENTION_SEAT_ID must be set.",
            )
            return

        payload = {
            "seatId": seat_id,
            "eventId": eid,
            "idempotencyKey": _uuid(),
        }

        booking_id = None
        try:
            with self.client.post(
                "/api/v1/bookings",
                json=payload,
                name="/api/v1/bookings [same-seat-contention]",
                catch_response=True,
            ) as resp:
                if resp.status_code == 200:
                    booking_data = resp.json()
                    booking_id = booking_data.get("id")
                    if booking_data.get("seatId") != seat_id or booking_data.get("eventId") != eid:
                        shared.incr("contention_unexpected_errors")
                        resp.failure(
                            f"Returned booking target mismatch: expected ({eid}, {seat_id}), "
                            f"got ({booking_data.get('eventId')}, {booking_data.get('seatId')})"
                        )
                    else:
                        shared.incr("contention_wins")
                        resp.success()
                elif resp.status_code == 409:
                    shared.incr("contention_conflicts")
                    resp.success()
                else:
                    shared.incr("contention_unexpected_errors")
                    resp.failure(f"Unexpected status: {resp.status_code} - {resp.text}")
        finally:
            if booking_id:
                self._cancel_booking_safely(
                    booking_id, "/api/v1/bookings/[id] [contention-release]"
                )

    # ------------------------------------------------------------------
    # Scenario 4: Repeated Requests Using the Same Idempotency Key
    # ------------------------------------------------------------------

    @tag("idempotency")
    @task(2)
    def replay_idempotency_key(self):
        """
        Replays an identical booking request (seatId, eventId, idempotencyKey)
        and verifies both calls resolve to the same booking ID, then cancels cleanly.
        """
        if shared.pool_error:
            self._fire_setup_failure("idempotency [setup-error]", shared.pool_error)
            return
        if not shared.pool_event_ids:
            return

        eid = random.choice(shared.pool_event_ids)
        seat = self._get_available_seat(eid)
        if not seat:
            return

        key = _uuid()
        payload = {
            "seatId": seat["id"],
            "eventId": eid,
            "idempotencyKey": key,
        }

        booking_id_1 = None
        with shared.pending_hold_scope():
            try:
                with self.client.post(
                    "/api/v1/bookings",
                    json=payload,
                    name="/api/v1/bookings [idempotency-call-1]",
                    catch_response=True,
                ) as resp1:
                    if resp1.status_code == 200:
                        resp1.success()
                        booking_id_1 = resp1.json().get("id")
                    elif resp1.status_code == 409:
                        resp1.success()
                        return
                    else:
                        resp1.failure(f"Call 1 unexpected status: {resp1.status_code} - {resp1.text}")
                        return

                with self.client.post(
                    "/api/v1/bookings",
                    json=payload,
                    name="/api/v1/bookings [idempotency-call-2-replay]",
                    catch_response=True,
                ) as resp2:
                    if resp2.status_code == 200:
                        b2 = resp2.json()
                        booking_id_2 = b2.get("id")
                        if booking_id_1 != booking_id_2:
                            resp2.failure(
                                f"Idempotency violation! Duplicate booking created: "
                                f"ID1={booking_id_1}, ID2={booking_id_2}"
                            )
                        elif b2.get("idempotencyKey") != key:
                            resp2.failure(
                                f"Idempotency key mismatch: Expected {key}, got {b2.get('idempotencyKey')}"
                            )
                        else:
                            resp2.success()
                    else:
                        resp2.failure(
                            f"Idempotency replay failed with status {resp2.status_code}: {resp2.text}"
                        )
            finally:
                if booking_id_1:
                    self._cancel_booking_safely(
                        booking_id_1, "/api/v1/bookings/[id] [idempotency-cleanup]"
                    )

    # ------------------------------------------------------------------
    # Scenario 5: Full Lifecycle (Confirm vs Cancel)
    # ------------------------------------------------------------------

    @tag("lifecycle")
    @task(2)
    def lifecycle_confirm(self):
        """
        Complete reservation lifecycle ending in CONFIRMED.
        WARNING: Successful confirmations permanently consume seats. Requires a
        dedicated SEATLOCK_TEST_EVENT_ID pool (or explicit SEATLOCK_ALLOW_CONFIRMS=true).
        HTTP 400/409 on /confirm are marked as confirmation FAILURES, never successes.
        Once the disposable pool is exhausted, reports exhaustion once and gracefully
        disables further confirmation attempts.
        """
        if shared.confirm_pool_exhausted:
            return
        if shared.pool_error:
            self._fire_setup_failure("lifecycle-confirm [setup-error]", shared.pool_error)
            return
        if not shared.allow_confirms:
            self._fire_setup_failure(
                "lifecycle-confirm [pool-guard]",
                "lifecycle_confirm() refused to permanently consume seats without a "
                "dedicated SEATLOCK_TEST_EVENT_ID (or SEATLOCK_ALLOW_CONFIRMS=true).",
            )
            return
        if not shared.pool_event_ids:
            return

        candidate_events = list(shared.pool_event_ids)
        random.shuffle(candidate_events)
        eid = None
        seat = None
        saw_api_error = False
        saw_transient = False
        for candidate_eid in candidate_events:
            candidate_seat, state = self._lookup_pool_seat(candidate_eid)
            if state == "AVAILABLE" and candidate_seat is not None:
                eid = candidate_eid
                seat = candidate_seat
                break
            if state == "API_ERROR":
                saw_api_error = True
            elif state == "TRANSIENTLY_UNAVAILABLE":
                saw_transient = True

        if not seat or eid is None:
            if not saw_api_error and not saw_transient and not shared.has_active_pending_holds():
                if shared.mark_confirm_pool_exhausted():
                    msg = (
                        f"No AVAILABLE seats remain in pool event(s) {shared.pool_event_ids}; "
                        f"successful confirmations permanently consume seats. Disabling further "
                        f"lifecycle_confirm() attempts — seed a fresh disposable event pool."
                    )
                    print(f"[POOL EXHAUSTED] {msg}")
                    self._fire_setup_failure("lifecycle-confirm [pool-exhausted]", msg)
            return

        payload = {
            "seatId": seat["id"],
            "eventId": eid,
            "idempotencyKey": _uuid(),
        }

        booking_id = None
        confirmed = False

        with shared.pending_hold_scope():
            # Step 1: Create
            with self.client.post(
                "/api/v1/bookings",
                json=payload,
                name="/api/v1/bookings [lifecycle-create]",
                catch_response=True,
            ) as resp:
                if resp.status_code == 200:
                    resp.success()
                    booking_id = resp.json().get("id")
                elif resp.status_code == 409:
                    # Expected booking conflict when another user grabbed the seat first
                    shared.incr("lifecycle_create_conflicts")
                    resp.success()
                    return
                else:
                    resp.failure(f"Create failed: {resp.status_code} - {resp.text}")
                    return

            if not booking_id:
                return

            try:
                # Step 2: Poll status
                with self.client.get(
                    f"/api/v1/bookings/{booking_id}",
                    name="/api/v1/bookings/[id] [poll]",
                    catch_response=True,
                ) as resp:
                    if resp.status_code == 200:
                        resp.success()
                    else:
                        resp.failure(f"Poll failed: {resp.status_code} - {resp.text}")

                # Step 3: Confirm — 400 and 409 MUST fail confirmation reporting
                with self.client.post(
                    f"/api/v1/bookings/{booking_id}/confirm",
                    name="/api/v1/bookings/[id]/confirm",
                    catch_response=True,
                ) as resp:
                    if resp.status_code == 200:
                        body = resp.json()
                        if body.get("status") == "CONFIRMED":
                            resp.success()
                            confirmed = True
                            shared.incr("lifecycle_confirm_successes")
                        else:
                            shared.incr("lifecycle_confirm_failures")
                            resp.failure(f"Unexpected status after confirm: {body.get('status')}")
                    elif resp.status_code in (400, 409):
                        shared.incr("lifecycle_confirm_failures")
                        resp.failure(f"Confirm rejected ({resp.status_code}): {resp.text}")
                    else:
                        shared.incr("lifecycle_confirm_failures")
                        resp.failure(f"Confirm unexpected error ({resp.status_code}): {resp.text}")
            finally:
                # Defensive cleanup only when booking remains PENDING; never ignore cleanup failure
                if booking_id and not confirmed:
                    self._cleanup_booking_if_pending(booking_id)

    @tag("lifecycle")
    @task(2)
    def lifecycle_cancel(self):
        """
        Complete non-destructive lifecycle journey ending in CANCELLED, returning
        the seat back to AVAILABLE for repeatable load tests.
        """
        if shared.pool_error:
            self._fire_setup_failure("lifecycle-cancel [setup-error]", shared.pool_error)
            return
        if not shared.pool_event_ids:
            return

        eid = random.choice(shared.pool_event_ids)
        seat = self._get_available_seat(eid)
        if not seat:
            return

        payload = {
            "seatId": seat["id"],
            "eventId": eid,
            "idempotencyKey": _uuid(),
        }

        booking_id = None
        cancel_attempted = False
        cancel_succeeded = False
        with shared.pending_hold_scope():
            try:
                with self.client.post(
                    "/api/v1/bookings",
                    json=payload,
                    name="/api/v1/bookings [lifecycle-create]",
                    catch_response=True,
                ) as resp:
                    if resp.status_code == 200:
                        resp.success()
                        booking_id = resp.json().get("id")
                    elif resp.status_code == 409:
                        shared.incr("lifecycle_create_conflicts")
                        resp.success()
                        return
                    else:
                        resp.failure(f"Create failed: {resp.status_code} - {resp.text}")
                        return

                if not booking_id:
                    return

                with self.client.get(
                    f"/api/v1/bookings/{booking_id}",
                    name="/api/v1/bookings/[id] [poll]",
                    catch_response=True,
                ) as resp:
                    if resp.status_code == 200:
                        resp.success()
                    else:
                        resp.failure(f"Poll failed: {resp.status_code} - {resp.text}")

                cancel_attempted = True
                with self.client.delete(
                    f"/api/v1/bookings/{booking_id}",
                    name="/api/v1/bookings/[id] [cancel]",
                    catch_response=True,
                ) as resp:
                    if resp.status_code == 200:
                        resp.success()
                        cancel_succeeded = True
                    else:
                        resp.failure(
                            f"Cancel failed for booking {booking_id}: "
                            f"{resp.status_code} - {resp.text}"
                        )
            finally:
                if booking_id and not cancel_succeeded and not cancel_attempted:
                    self._cleanup_booking_if_pending(booking_id)

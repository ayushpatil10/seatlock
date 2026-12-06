import contextlib
import os
import threading
import time
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import locustfile


class FakeResponse:
    def __init__(self, status_code: int, payload=None, text: str = ""):
        self.status_code = status_code
        self._payload = payload if payload is not None else {}
        self.text = text
        self.marked_success = False
        self.failure_reason = None

    def json(self):
        return self._payload

    def success(self):
        self.marked_success = True

    def failure(self, reason: str):
        self.failure_reason = reason


class FakeClient:
    def __init__(self, responders):
        self._responders = list(responders)
        self.calls = []
        self.responses = []

    def _next(self, method: str, url: str, **kwargs):
        self.calls.append((method, url, kwargs))
        handler = self._responders.pop(0)
        resp = handler(method, url, kwargs) if callable(handler) else handler
        self.responses.append(resp)
        return resp

    @contextlib.contextmanager
    def _ctx(self, method: str, url: str, **kwargs):
        yield self._next(method, url, **kwargs)

    def get(self, url: str, **kwargs):
        if kwargs.get("catch_response"):
            return self._ctx("GET", url, **kwargs)
        return self._next("GET", url, **kwargs)

    def post(self, url: str, **kwargs):
        if kwargs.get("catch_response"):
            return self._ctx("POST", url, **kwargs)
        return self._next("POST", url, **kwargs)

    def delete(self, url: str, **kwargs):
        if kwargs.get("catch_response"):
            return self._ctx("DELETE", url, **kwargs)
        return self._next("DELETE", url, **kwargs)


def make_user(client: FakeClient):
    user = locustfile.SeatLockUser.__new__(locustfile.SeatLockUser)
    user.client = client
    req_events = MagicMock()
    user.environment = SimpleNamespace(events=SimpleNamespace(request=req_events))
    return user, req_events


def reset_shared():
    locustfile.shared = locustfile.SharedData()


class TestLocustFilePhase3(unittest.TestCase):
    def setUp(self):
        reset_shared()

    def test_validate_contention_target_requires_env_matching_seat_and_available_status(self):
        seats_map = {
            10: [
                {"id": 101, "eventId": 10, "status": "AVAILABLE"},
                {"id": 102, "eventId": 10, "status": "BOOKED"},
            ]
        }

        err_missing = locustfile.validate_contention_target(None, None, None, None, seats_map)
        self.assertIsNotNone(err_missing)
        self.assertIn("SEATLOCK_CONTENTION_EVENT_ID", err_missing)

        err_wrong_seat = locustfile.validate_contention_target(10, None, 999, None, seats_map)
        self.assertIsNotNone(err_wrong_seat)
        self.assertIn("does not belong", err_wrong_seat)

        err_not_available = locustfile.validate_contention_target(10, None, 102, None, seats_map)
        self.assertIsNotNone(err_not_available)
        self.assertIn("AVAILABLE", err_not_available)

        ok = locustfile.validate_contention_target(10, None, 101, None, seats_map)
        self.assertIsNone(ok)

    def test_get_available_seat_excludes_shared_contention_seat(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={
                10: [
                    {"id": 101, "eventId": 10, "status": "AVAILABLE"},
                    {"id": 102, "eventId": 10, "status": "AVAILABLE"},
                ]
            },
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )

        client = FakeClient([
            FakeResponse(
                200,
                [
                    {"id": 101, "eventId": 10, "status": "AVAILABLE"},
                    {"id": 102, "eventId": 10, "status": "AVAILABLE"},
                ],
            ),
            FakeResponse(200, [{"id": 101, "eventId": 10, "status": "AVAILABLE"}]),
        ])
        user, _ = make_user(client)

        selected = user._get_available_seat(10)
        self.assertIsNotNone(selected)
        self.assertEqual(102, selected["id"])

        # Only contention seat left AVAILABLE -> excluded, returns None so lifecycle_confirm never consumes it
        none_when_only_contention = user._get_available_seat(10)
        self.assertIsNone(none_when_only_contention)

    def test_same_seat_contention_targets_shared_seat_with_unique_keys_and_cleans_up(self):
        locustfile.shared.update(
            all_event_ids=[10, 20],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 101, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )

        # User 1 wins and cancels; User 2 hits expected 409 conflict
        client1 = FakeClient([
            FakeResponse(200, {"id": 55, "seatId": 101, "eventId": 10, "status": "PENDING"}),
            FakeResponse(200, {"id": 55, "status": "CANCELLED"}),
        ])
        client2 = FakeClient([
            FakeResponse(409, text="Seat already locked"),
        ])

        u1, _ = make_user(client1)
        u2, _ = make_user(client2)
        u1.book_same_seat_contention()
        u2.book_same_seat_contention()

        p1 = client1.calls[0][2]["json"]
        p2 = client2.calls[0][2]["json"]
        self.assertEqual((10, 101), (p1["eventId"], p1["seatId"]))
        self.assertEqual((10, 101), (p2["eventId"], p2["seatId"]))
        self.assertNotEqual(p1["idempotencyKey"], p2["idempotencyKey"])
        self.assertEqual(("DELETE", "/api/v1/bookings/55"), client1.calls[1][:2])
        self.assertTrue(client1.responses[0].marked_success)
        self.assertTrue(client1.responses[1].marked_success)
        self.assertTrue(client2.responses[0].marked_success)
        self.assertEqual(1, locustfile.shared.contention_wins)
        self.assertEqual(1, locustfile.shared.contention_conflicts)
        self.assertEqual(0, locustfile.shared.cleanup_failures)

    def test_same_seat_contention_unconfigured_fires_setup_error(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 101, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=None,
            contention_seat_id=None,
            contention_error="Same-seat contention target is not configured.",
            pool_error=None,
            allow_confirms=False,
        )
        client = FakeClient([])
        user, req_events = make_user(client)
        user.book_same_seat_contention()

        self.assertEqual([], client.calls)
        req_events.fire.assert_called_once()
        _, kwargs = req_events.fire.call_args
        self.assertEqual("same-seat-contention [setup-error]", kwargs["name"])
        self.assertIsInstance(kwargs["exception"], RuntimeError)

    def test_lifecycle_confirm_marks_400_and_409_as_failures_and_cleans_up_pending(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 101, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )

        for status_code in (400, 409):
            reset_shared()
            locustfile.shared.update(
                all_event_ids=[10],
                pool_event_ids=[10],
                seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
                contention_event_id=10,
                contention_seat_id=101,
                contention_error=None,
                pool_error=None,
                allow_confirms=True,
            )
            client = FakeClient([
                FakeResponse(200, [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]),  # check-available
                FakeResponse(200, {"id": 77, "status": "PENDING"}),                      # create
                FakeResponse(200, {"id": 77, "status": "PENDING"}),                      # poll
                FakeResponse(status_code, text="confirm rejected"),                      # confirm -> FAIL
                FakeResponse(200, {"id": 77, "status": "PENDING"}),                      # cleanup check
                FakeResponse(200, {"id": 77, "status": "CANCELLED"}),                    # cleanup delete
            ])
            user, _ = make_user(client)
            user.lifecycle_confirm()

            confirm_resp = client.responses[3]
            cleanup_delete_resp = client.responses[5]
            self.assertFalse(confirm_resp.marked_success)
            self.assertIsNotNone(confirm_resp.failure_reason)
            self.assertEqual(("DELETE", "/api/v1/bookings/77"), client.calls[5][:2])
            self.assertTrue(cleanup_delete_resp.marked_success)
            self.assertEqual(1, locustfile.shared.lifecycle_confirm_failures)
            self.assertEqual(0, locustfile.shared.cleanup_failures)

    def test_lifecycle_confirm_reports_failed_cleanup_instead_of_ignoring(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )
        client = FakeClient([
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]),
            FakeResponse(200, {"id": 88, "status": "PENDING"}),
            FakeResponse(200, {"id": 88, "status": "PENDING"}),
            FakeResponse(500, text="server error"),
            FakeResponse(200, {"id": 88, "status": "PENDING"}),
            FakeResponse(500, text="delete failed"),
        ])
        user, _ = make_user(client)
        user.lifecycle_confirm()

        self.assertIsNotNone(client.responses[3].failure_reason)
        self.assertIsNotNone(client.responses[5].failure_reason)
        self.assertEqual(1, locustfile.shared.cleanup_failures)

    def test_lifecycle_cancel_failed_delete_does_not_trigger_duplicate_delete(self):
        for failure_status in (409, 500):
            reset_shared()
            locustfile.shared.update(
                all_event_ids=[10],
                pool_event_ids=[10],
                seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
                contention_event_id=10,
                contention_seat_id=101,
                contention_error=None,
                pool_error=None,
                allow_confirms=True,
            )
            client = FakeClient([
                FakeResponse(200, [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]),  # check-available
                FakeResponse(200, {"id": 91, "status": "PENDING"}),                      # create
                FakeResponse(200, {"id": 91, "status": "PENDING"}),                      # poll
                FakeResponse(failure_status, text="cancel error"),                       # Step 3 cancel fails
            ])
            user, _ = make_user(client)
            user.lifecycle_cancel()

            delete_calls = [c for c in client.calls if c[0] == "DELETE"]
            self.assertEqual(1, len(delete_calls), "Failed cancel must not trigger duplicate DELETE")
            self.assertIsNotNone(client.responses[3].failure_reason)
            self.assertEqual(0, locustfile.shared.cleanup_failures)

    def test_cleanup_if_pending_checks_get_and_runs_at_most_one_delete(self):
        # Case 1: STILL PENDING -> GET followed by single DELETE; failed DELETE counts once
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )
        client_pending = FakeClient([
            FakeResponse(200, {"id": 92, "status": "PENDING"}),
            FakeResponse(500, text="cleanup delete failed"),
        ])
        user_pending, _ = make_user(client_pending)
        self.assertFalse(user_pending._cleanup_booking_if_pending(92))
        self.assertEqual(
            [("GET", "/api/v1/bookings/92"), ("DELETE", "/api/v1/bookings/92")],
            [c[:2] for c in client_pending.calls],
        )
        self.assertEqual(1, locustfile.shared.cleanup_failures)

        # Case 2: Already EXPIRED/CONFIRMED/CANCELLED -> GET only, zero DELETEs
        reset_shared()
        for terminal_status in ("EXPIRED", "CONFIRMED", "CANCELLED"):
            client_non_pending = FakeClient([
                FakeResponse(200, {"id": 93, "status": terminal_status}),
            ])
            user_np, _ = make_user(client_non_pending)
            self.assertFalse(user_np._cleanup_booking_if_pending(93))
            self.assertEqual([("GET", "/api/v1/bookings/93")], [c[:2] for c in client_non_pending.calls])
            self.assertEqual(0, locustfile.shared.cleanup_failures)

        # Case 3: Cleanup GET fails -> counts cleanup failure once and does NOT send DELETE
        reset_shared()
        client_get_err = FakeClient([
            FakeResponse(404, text="booking missing"),
        ])
        user_err, _ = make_user(client_get_err)
        self.assertFalse(user_err._cleanup_booking_if_pending(94))
        self.assertEqual([("GET", "/api/v1/bookings/94")], [c[:2] for c in client_get_err.calls])
        self.assertEqual(1, locustfile.shared.cleanup_failures)

    def test_pool_guard_prevents_unintentional_seat_exhaustion_without_test_event_id(self):
        pool, allow_confirms, err, warnings = locustfile.resolve_pool_config(
            discovered_event_ids=[1, 2],
            seats_by_event={
                1: [{"id": 11, "status": "AVAILABLE"}],
                2: [{"id": 21, "status": "AVAILABLE"}],
            },
            test_event_id=None,
            test_event_err=None,
            allow_confirms_flag=None,
            allow_confirms_err=None,
        )
        self.assertIsNone(err)
        self.assertEqual([1, 2], pool)
        self.assertFalse(allow_confirms)
        self.assertTrue(any("SEATLOCK_TEST_EVENT_ID" in w for w in warnings))

        # Dedicated disposable event restricts target pool and warns about permanent consumption
        pool2, allow_confirms2, err2, warnings2 = locustfile.resolve_pool_config(
            discovered_event_ids=[1, 2],
            seats_by_event={
                1: [{"id": 11, "status": "AVAILABLE"}],
                2: [{"id": 21, "status": "AVAILABLE"}],
            },
            test_event_id=2,
            test_event_err=None,
            allow_confirms_flag=None,
            allow_confirms_err=None,
        )
        self.assertIsNone(err2)
        self.assertEqual([2], pool2)
        self.assertTrue(allow_confirms2)
        self.assertTrue(any("permanently consume" in w for w in warnings2))

    def test_lifecycle_cancel_interrupted_before_delete_checks_get_and_cleans_up_pending(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )

        def fail_poll(_method, _url, _kwargs):
            raise RuntimeError("transient client timeout during poll")

        client = FakeClient([
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]),  # check-available
            FakeResponse(200, {"id": 95, "status": "PENDING"}),                      # create
            fail_poll,                                                               # poll interrupted
            FakeResponse(200, {"id": 95, "status": "PENDING"}),                      # cleanup GET check
            FakeResponse(200, {"id": 95, "status": "CANCELLED"}),                    # single cleanup DELETE
        ])
        user, _ = make_user(client)
        with self.assertRaises(RuntimeError):
            user.lifecycle_cancel()

        self.assertEqual(
            [
                ("GET", "/api/v1/events/10/seats"),
                ("POST", "/api/v1/bookings"),
                ("GET", "/api/v1/bookings/95"),
                ("GET", "/api/v1/bookings/95"),
                ("DELETE", "/api/v1/bookings/95"),
            ],
            [c[:2] for c in client.calls],
        )
        self.assertEqual(0, locustfile.shared.cleanup_failures)

    def test_book_random_seat_excludes_contention_seat(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={
                10: [
                    {"id": 101, "eventId": 10, "status": "AVAILABLE"},
                    {"id": 102, "eventId": 10, "status": "AVAILABLE"},
                ]
            },
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )
        client = FakeClient([
            FakeResponse(200, {"id": 99, "seatId": 102, "eventId": 10, "status": "PENDING"}),
            FakeResponse(200, {"id": 99, "status": "CANCELLED"}),
        ])
        user, _ = make_user(client)
        user.book_random_seat()

        self.assertEqual(102, client.calls[0][2]["json"]["seatId"])
        self.assertEqual(("DELETE", "/api/v1/bookings/99"), client.calls[1][:2])

    def test_concurrent_on_start_initializes_once_across_threads(self):
        barrier = threading.Barrier(4)
        env_patch = {
            "SEATLOCK_TEST_EVENT_ID": "10",
            "SEATLOCK_CONTENTION_EVENT_ID": "10",
            "SEATLOCK_CONTENTION_SEAT_ID": "101",
        }
        setup_clients = []
        errors = []

        def worker():
            def slow_get(_method, url, _kwargs):
                time.sleep(0.03)
                if url == "/api/v1/events":
                    return FakeResponse(200, [{"id": 10}])
                return FakeResponse(
                    200,
                    [
                        {"id": 101, "eventId": 10, "status": "AVAILABLE"},
                        {"id": 102, "eventId": 10, "status": "AVAILABLE"},
                    ],
                )

            c = FakeClient([slow_get, slow_get])
            setup_clients.append(c)
            user, _ = make_user(c)
            try:
                barrier.wait(timeout=2)
                user.on_start()
            except Exception as exc:
                errors.append(exc)

        with patch.dict(os.environ, env_patch, clear=False):
            threads = [threading.Thread(target=worker) for _ in range(4)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=5)

        self.assertEqual([], errors)
        self.assertTrue(locustfile.shared.initialized)
        self.assertTrue(locustfile.shared.ready)
        total_http_calls = sum(len(c.calls) for c in setup_clients)
        # Exactly one worker ran GET /events + GET /events/10/seats
        self.assertEqual(2, total_http_calls)

    def test_failed_initialization_stops_repeated_requests_across_users(self):
        failing_client = FakeClient([
            FakeResponse(503, text="backend unavailable"),
        ])
        user1, _ = make_user(failing_client)
        user1.on_start()

        self.assertTrue(locustfile.shared.initialized)
        self.assertFalse(locustfile.shared.ready)
        self.assertIn("503", locustfile.shared.init_error)
        self.assertEqual(1, len(failing_client.calls))

        # Subsequent users must not repeatedly hit /api/v1/events after failed init
        extra_client = FakeClient([])
        user2, req_events2 = make_user(extra_client)
        user2.on_start()
        self.assertEqual([], extra_client.calls)

        # Booking task surfaces the recorded setup failure clearly without hitting backend
        user2.lifecycle_confirm()
        req_events2.fire.assert_called_once()
        self.assertEqual(
            "lifecycle-confirm [setup-error]",
            req_events2.fire.call_args[1]["name"],
        )

    def test_populate_shared_data_connection_error_records_failure_without_retries(self):
        with patch("requests.get", side_effect=OSError("connection refused")) as mock_get:
            locustfile._populate_shared_data("http://localhost:8080")
            # Second call is a no-op once initialization already settled with failure
            locustfile._populate_shared_data("http://localhost:8080")

        self.assertEqual(1, mock_get.call_count)
        self.assertTrue(locustfile.shared.initialized)
        self.assertFalse(locustfile.shared.ready)
        self.assertIn("connection refused", locustfile.shared.init_error)

    def test_repeated_lifecycle_confirm_on_exhausted_pool_disables_gracefully_after_single_report(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 102, "eventId": 10, "status": "BOOKED"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )

        client = FakeClient([
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "BOOKED"}]),
        ])
        user, req_events = make_user(client)

        # First call discovers exhaustion; calls 2..5 must stop immediately without HTTP or CONFIG spam
        for _ in range(5):
            user.lifecycle_confirm()

        self.assertTrue(locustfile.shared.confirm_pool_exhausted)
        self.assertFalse(locustfile.shared.allow_confirms)
        self.assertEqual(1, len(client.calls))
        self.assertEqual(1, req_events.fire.call_count)
        self.assertEqual("lifecycle-confirm [pool-exhausted]", req_events.fire.call_args[1]["name"])

    def test_lifecycle_confirm_seats_api_non_200_does_not_permanently_exhaust_pool(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )
        client = FakeClient([
            FakeResponse(503, text="temporary backend error"),
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]),
            FakeResponse(200, {"id": 201, "status": "PENDING"}),
            FakeResponse(200, {"id": 201, "status": "PENDING"}),
            FakeResponse(200, {"id": 201, "status": "CONFIRMED"}),
        ])
        user, req_events = make_user(client)

        # Iteration 1 sees 503 -> must NOT disable confirms
        user.lifecycle_confirm()
        self.assertFalse(locustfile.shared.confirm_pool_exhausted)
        self.assertTrue(locustfile.shared.allow_confirms)
        self.assertIsNotNone(client.responses[0].failure_reason)
        req_events.fire.assert_not_called()

        # Iteration 2 recovers cleanly and confirms
        user.lifecycle_confirm()
        self.assertEqual(1, locustfile.shared.lifecycle_confirm_successes)
        self.assertFalse(locustfile.shared.confirm_pool_exhausted)

    def test_lifecycle_confirm_network_timeout_does_not_permanently_exhaust_pool(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )

        def raise_timeout(_method, _url, _kwargs):
            raise TimeoutError("seat lookup timed out")

        client = FakeClient([
            raise_timeout,
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]),
            FakeResponse(200, {"id": 202, "status": "PENDING"}),
            FakeResponse(200, {"id": 202, "status": "PENDING"}),
            FakeResponse(200, {"id": 202, "status": "CONFIRMED"}),
        ])
        user, req_events = make_user(client)

        user.lifecycle_confirm()
        self.assertFalse(locustfile.shared.confirm_pool_exhausted)
        self.assertTrue(locustfile.shared.allow_confirms)
        req_events.fire.assert_called_once()
        self.assertEqual(
            "/api/v1/events/[id]/seats [check-available]",
            req_events.fire.call_args[1]["name"],
        )

        # Confirmation attempts resume cleanly on recovery
        user.lifecycle_confirm()
        self.assertEqual(1, locustfile.shared.lifecycle_confirm_successes)

    def test_lifecycle_confirm_temporarily_pending_seats_do_not_exhaust_pool(self):
        locustfile.shared.update(
            all_event_ids=[10],
            pool_event_ids=[10],
            seats_by_event={10: [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]},
            contention_event_id=10,
            contention_seat_id=101,
            contention_error=None,
            pool_error=None,
            allow_confirms=True,
        )
        client = FakeClient([
            # 1) Explicit LOCKED/PENDING status on seat
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "LOCKED"}]),
            # 2) In-flight reversible BOOKED hold from another concurrent greenlet
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "BOOKED"}]),
            # 3) Hold released back to AVAILABLE -> confirmation resumes and succeeds
            FakeResponse(200, [{"id": 102, "eventId": 10, "status": "AVAILABLE"}]),
            FakeResponse(200, {"id": 203, "status": "PENDING"}),
            FakeResponse(200, {"id": 203, "status": "PENDING"}),
            FakeResponse(200, {"id": 203, "status": "CONFIRMED"}),
        ])
        user, req_events = make_user(client)

        # Case 1: LOCKED seat is transient
        user.lifecycle_confirm()
        self.assertFalse(locustfile.shared.confirm_pool_exhausted)
        self.assertTrue(locustfile.shared.allow_confirms)

        # Case 2: active in-flight hold makes BOOKED pool transiently unavailable
        with locustfile.shared.pending_hold_scope():
            user.lifecycle_confirm()
        self.assertFalse(locustfile.shared.confirm_pool_exhausted)
        self.assertTrue(locustfile.shared.allow_confirms)
        req_events.fire.assert_not_called()

        # Case 3: once hold completes/cancels, confirm succeeds
        user.lifecycle_confirm()
        self.assertEqual(1, locustfile.shared.lifecycle_confirm_successes)

    def test_setup_get_requests_use_explicit_10s_timeout_and_handle_timeout_cleanly(self):
        env_patch = {
            "SEATLOCK_TEST_EVENT_ID": "10",
            "SEATLOCK_CONTENTION_EVENT_ID": "10",
            "SEATLOCK_CONTENTION_SEAT_ID": "101",
        }
        with patch.dict(os.environ, env_patch, clear=False):
            client_ok = FakeClient([
                FakeResponse(200, [{"id": 10}]),
                FakeResponse(
                    200,
                    [
                        {"id": 101, "eventId": 10, "status": "AVAILABLE"},
                        {"id": 102, "eventId": 10, "status": "AVAILABLE"},
                    ],
                ),
            ])
            user_ok, _ = make_user(client_ok)
            user_ok.on_start()

            self.assertEqual(2, len(client_ok.calls))
            self.assertEqual(10, client_ok.calls[0][2].get("timeout"))
            self.assertEqual(10, client_ok.calls[1][2].get("timeout"))

            # Timeout during /api/v1/events is handled without indefinite blocking or retries
            reset_shared()

            def raise_events_timeout(_method, _url, _kwargs):
                raise TimeoutError("events request timed out")

            client_timeout = FakeClient([raise_events_timeout])
            user_timeout, _ = make_user(client_timeout)
            user_timeout.on_start()

            self.assertEqual(10, client_timeout.calls[0][2].get("timeout"))
            self.assertTrue(locustfile.shared.initialized)
            self.assertFalse(locustfile.shared.ready)
            self.assertIn("timed out", locustfile.shared.init_error)

            # Subsequent worker user does not re-hit /events after recorded timeout failure
            client_next = FakeClient([])
            user_next, _ = make_user(client_next)
            user_next.on_start()
            self.assertEqual([], client_next.calls)


if __name__ == "__main__":
    unittest.main()

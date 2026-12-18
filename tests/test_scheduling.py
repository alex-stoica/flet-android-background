import asyncio
import unittest
from unittest.mock import AsyncMock, patch

from flet_android_background import BackgroundTasks, ForegroundService, WorkSpec


class SchedulingTests(unittest.IsolatedAsyncioTestCase):
    async def test_member_can_stop_itself_and_clean_up_a_peer(self):
        service = AsyncMock()
        group = BackgroundTasks(service)
        cleaned = asyncio.Event()

        async def first():
            try:
                await group.stop("first")
            finally:
                await group.stop("peer")
                await asyncio.sleep(0)
                cleaned.set()

        await group.start("peer", asyncio.Event().wait)
        await group.start("first", first)
        await asyncio.wait_for(cleaned.wait(), 2)
        await group.stop()
        self.assertEqual(group.running, ())
        service.stop_foreground_service.assert_awaited_once()

    async def test_cancelled_stop_preserves_nested_cleanup(self):
        service = AsyncMock()
        group = BackgroundTasks(service)
        entered, release, cleaned = asyncio.Event(), asyncio.Event(), asyncio.Event()

        async def first():
            try:
                await asyncio.Event().wait()
            finally:
                entered.set()
                await release.wait()
                await group.stop("peer")
                cleaned.set()

        await group.start("peer", asyncio.Event().wait)
        await group.start("first", first)
        caller = asyncio.create_task(group.stop("first"))
        await asyncio.wait_for(entered.wait(), 2)
        caller.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await caller
        release.set()
        await asyncio.wait_for(cleaned.wait(), 2)
        await group.stop()
        service.stop_foreground_service.assert_awaited_once()

    async def test_notification_arguments_checked_before_rpc(self):
        service = ForegroundService()
        service._call = AsyncMock()
        for value in (True, 1.5, 0, -1, 2**31, 2**32 + 1):
            with self.assertRaises(ValueError):
                await service.start_foreground_service(notification_id=value)
        for actions in ("done", b"done", [""], [1]):
            with self.assertRaises(ValueError):
                await service.configure_notification_work("jobs:handle", actions)
        with self.assertRaises(TypeError):
            await service.configure_notification_work("jobs:handle", [], "false")
        service._call.assert_not_called()
        await service.start_foreground_service(notification_id=2**31 - 1)
        self.assertEqual(service._call.await_args.kwargs["id"], 2**31 - 1)
        with patch("flet_android_background.service.runtime_context", return_value={}):
            await service.configure_notification_work("jobs:handle", iter(["done"]))
        self.assertEqual(service._call.await_args.kwargs["actions"], ["done"])

    async def test_parallel(self):
        service = AsyncMock()
        group = BackgroundTasks(service, title="Group")
        for name in ("sync", "export"):
            self.assertTrue(await group.start(name, asyncio.Event().wait))
        self.assertFalse(await group.start("sync", asyncio.Event().wait))
        service.start_foreground_service.assert_awaited_once_with(title="Group")
        await group.stop("sync")
        self.assertEqual(group.running, ("export",))
        service.stop_foreground_service.assert_not_called()
        await group.stop()
        service.stop_foreground_service.assert_awaited_once()
        self.assertEqual(group.running, ())

    async def test_slow_member_cannot_stop_peer(self):
        service = AsyncMock()
        group = BackgroundTasks(service)
        group._runner._cleanup_timeout = 0.03
        release, started = asyncio.Event(), asyncio.Event()

        async def slow():
            try:
                started.set()
                await asyncio.Event().wait()
            finally:
                await release.wait()

        await group.start("slow", slow)
        await group.start("peer", asyncio.Event().wait)
        await started.wait()
        try:
            with self.assertRaises(TimeoutError):
                await group.stop("slow")
            await asyncio.sleep(0.08)
            service.stop_foreground_service.assert_not_called()
            self.assertIn("peer", group.running)
            self.assertIsNone(group.error)
        finally:
            release.set()
            await group.stop()
        service.stop_foreground_service.assert_awaited_once()

    async def test_group_exposes_native_stop_failure(self):
        service = AsyncMock()
        failure = RuntimeError("native stop failed")
        service.stop_foreground_service.side_effect = failure
        group = BackgroundTasks(service)
        await group.start("one", asyncio.Event().wait)
        with self.assertRaisesRegex(RuntimeError, "native stop failed"):
            await group.stop()
        self.assertIs(group.error, failure)

    async def test_failed_member_and_native_stop(self):
        from types import SimpleNamespace
        service = AsyncMock()
        service._owner = "owner"
        group = BackgroundTasks(service)
        await group.start("healthy", asyncio.Event().wait)
        await group.start("failed", AsyncMock(side_effect=RuntimeError("test")))
        await asyncio.sleep(.01)
        self.assertIsInstance(group.errors["failed"], RuntimeError)
        self.assertEqual(group.running, ("healthy",))
        await service.on_stopped(SimpleNamespace(data="owner"))
        self.assertEqual(group.running, ())

    async def test_session_close(self):
        service = AsyncMock()
        group = BackgroundTasks(service)
        await group.start("one", asyncio.Event().wait)
        await group.start("two", asyncio.Event().wait)
        await group.on_session_close()
        self.assertEqual(group.running, ())
        service.stop_foreground_service.assert_not_called()
        with self.assertRaises(RuntimeError):
            await group.start("closed", asyncio.Event().wait)

    async def test_constraints_chain_and_calendar(self):
        service = ForegroundService()
        service._call = AsyncMock()
        with patch("flet_android_background.service.runtime_context", return_value={}):
            await service.enqueue_work("jobs:handle", unique_name="u", requires_charging=True,
                                       requires_wifi=True, battery_not_low=True)
            args = service._call.await_args.kwargs
            self.assertEqual(args["unique"], "u")
            self.assertTrue(args["charging"] and args["wifi"] and args["battery"])
            await service.enqueue_chain([dict(handler="jobs:handle", delay_seconds=i) for i in (0, 3)])
            self.assertEqual([s["delay_ms"] for s in service._call.await_args.kwargs["steps"]], [0, 3000])
            await service.schedule_calendar("c", "jobs:handle", hour=7, minute=0, timezone="UTC", weekdays=[6, 0, 0])
            self.assertEqual(service._call.await_args.kwargs["days"], [0, 6])
            await service.on_android_event("boot", None)
            self.assertIsNone(service._call.await_args.kwargs["handler"])

    async def test_shared_spec(self):
        spec = WorkSpec("jobs:handle", {"tag": "x"}, requires_wifi=True, delay_seconds=1.5)
        service = ForegroundService()
        service._call = AsyncMock()
        with patch("flet_android_background.service.runtime_context", return_value={}):
            await service.submit(spec)
            args = service._call.await_args.kwargs
            await service.enqueue_chain([spec])
            self.assertEqual(service._call.await_args.kwargs["steps"], [spec.arguments()])
            self.assertEqual(args, spec.arguments() | {"runtime": {}})
            self.assertTrue(args["wifi"])
            self.assertEqual(args["delay_ms"], 1500)

    async def test_reject_invalid(self):
        service = ForegroundService()
        service._call = AsyncMock()
        for opts in (dict(hour=24), dict(minute=-1), dict(weekdays=[]), dict(weekdays=[7]),
                     dict(missed="catch_up"), dict(timezone=""), dict(grace_seconds=-1)):
            with self.assertRaises(ValueError):
                await service.schedule_calendar("c", "jobs:go", **(dict(hour=0, minute=0, timezone="UTC") | opts))
        for opts in (dict(unique_name=" "), dict(requires_wifi=1), dict(battery_not_low=None)):
            with self.assertRaises((ValueError, TypeError)):
                await service.enqueue_work("jobs:go", **opts)
        with self.assertRaises(ValueError):
            await service.enqueue_chain([])
        with self.assertRaises(ValueError):
            await service.on_android_event("unknown", None)
        service._call.assert_not_called()

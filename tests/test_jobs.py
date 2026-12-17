import asyncio
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

from flet_android_background import ForegroundService, RetryWork, WorkItem
from flet_android_background.jobs import handler_name, run_worker


def generate(item):
    yield item


async def finish(item):
    await asyncio.sleep(0)
    item.progress(75)
    item.set_result(item.payload)
    assert item == WorkItem("id", 2, {"text": "é"})


def retry(item):
    raise RetryWork()


class PersistentWorkTests(unittest.IsolatedAsyncioTestCase):
    def test_payload_round_trip(self):
        from flet_android_background.jobs import WorkSpec
        for payload in ({1: "A", "1": "B"}, {"nested": [{1: "A"}]}, {"pair": (1, 2)}):
            with self.subTest(payload=payload), self.assertRaises((ValueError, TypeError)):
                WorkSpec(finish, payload).arguments()
        valid = {"items": [{"1": False, "data": [None, 42]}]}
        self.assertEqual(json.loads(WorkSpec(finish, valid).arguments()["payload"]), valid)

    def test_handler_reference(self):
        self.assertEqual(handler_name(finish), f"{__name__}:finish")
        for invalid in (generate, "__main__:handler", "pkg:object.method", lambda: None, None):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                handler_name(invalid)

    def test_worker_outcomes(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "result"
            for name, outcome in (("finish", "success"), ("retry", "retry"), ("absent", "failure"), ("generate", "failure")):
                job = {"id": "id", "attempt": 2, "handshake": True, "handler": f"{__name__}:{name}",
                       "payload": json.dumps({"text": "é"})}
                env = {"FLET_PYTHON_WORK": json.dumps(job), "FLET_PYTHON_WORK_RESULT": str(path)}
                with patch.dict(os.environ, env), patch("traceback.print_exc"):
                    run_worker()
                if name == "finish":
                    self.assertEqual(path.with_suffix(".ready").read_text(), "1")
                    self.assertEqual(path.with_suffix(".progress").read_text(), "75")
                    self.assertEqual(json.loads(path.with_suffix(".output").read_text()), json.loads(job["payload"]))
                self.assertEqual(path.read_text(), outcome)
                self.assertFalse(path.with_suffix(".tmp").exists())

    async def test_named_job_options_and_results(self):
        service = ForegroundService()
        with patch.object(ForegroundService, "_call", new_callable=AsyncMock) as call:
            await service.enqueue_work(finish, tag="sync", unique_name="daily", replace=True,
                                       backoff_seconds=15, backoff_policy="linear")
            options = call.await_args.kwargs
            self.assertTrue(options["replace"] and options["linear"])
            self.assertEqual((options["tag"], options["backoff"]), ("sync", 15))
            call.return_value = [{"result": '{"saved":true}', "progress": 75}]
            self.assertEqual((await service.find_work(tag="sync"))[0]["result"], {"saved": True})
            with self.assertRaises(ValueError):
                await service.cancel_matching(name="daily", tag="sync")

    async def test_enqueue(self):
        with patch.object(ForegroundService, "_call", new_callable=AsyncMock, return_value="id") as call:
            with patch("flet_android_background.service.runtime_context", return_value={"entry": "main.py"}):
                result = await ForegroundService().enqueue_work(finish, {"x": 4}, delay_seconds=.25,
                                                                 requires_network=True, max_attempts=2)
        self.assertEqual(result, "id")
        call.assert_awaited_once_with("enqueue_work", handler=f"{__name__}:finish", payload='{"x": 4}',
                                      delay_ms=250, network=True, attempts=2, runtime={"entry": "main.py"})

    async def test_invalid_work(self):
        for options in ({"max_attempts": True}, {"max_attempts": 0}, {"delay_seconds": -1},
                        {"delay_seconds": 1e100},
                        {"delay_seconds": float("inf")}, {"requires_network": "false"},
                        {"payload": []}, {"payload": {"x": float("nan")}}):
            with self.subTest(options=options), self.assertRaises((ValueError, TypeError)):
                await ForegroundService().enqueue_work(finish, **options)


class PayloadLimit(unittest.TestCase):
    def test_limit_counts_json_and_handler(self):
        from flet_android_background.jobs import WorkSpec
        for value in ("x" * 9300, "\u2603" * 1700):
            with self.assertRaisesRegex(ValueError, "9 KiB"):
                WorkSpec("jobs:task", {"text": value}).arguments()
        self.assertIn("payload", WorkSpec("jobs:task", {"text": "x" * 9000}).arguments())

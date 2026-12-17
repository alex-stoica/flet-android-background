import asyncio
import inspect
import json
import os
import re
import sys
from collections.abc import Awaitable, Callable
from dataclasses import KW_ONLY, dataclass
from math import isfinite
from typing import Literal
from importlib import import_module
from pathlib import Path


class RetryWork(Exception):
    """Request another WorkManager attempt."""


@dataclass(frozen=True)
class WorkItem:
    """Retries share an ID. Attempts start at one."""

    id: str
    attempt: int
    payload: dict

    def progress(self, percent: int):
        if type(percent) is not int or not 0 <= percent <= 100:
            raise ValueError("Invalid percentage")
        _report("progress", str(percent))

    def set_result(self, value):
        data = json.dumps(value, allow_nan=False)
        if len(data) > 8192 or json.loads(data) != value:
            raise ValueError("Expected up to 8 KiB of lossless JSON")
        _report("output", data)


def _report(kind, data):
    path = Path(os.environ["FLET_PYTHON_WORK_RESULT"] + "." + kind)
    tmp = path.with_suffix("." + kind + ".tmp")
    tmp.write_text(data, encoding="ascii")
    tmp.replace(path)


Handler = str | Callable[[WorkItem], Awaitable[None] | None]
AndroidEvent = Literal["boot", "time_changed", "timezone_changed", "locale_changed"]
WorkState = Literal["ENQUEUED", "RUNNING", "SUCCEEDED", "FAILED", "BLOCKED", "CANCELLED"]


@dataclass(frozen=True)
class WorkSpec:
    handler: Handler
    payload: dict | None = None
    _: KW_ONLY
    delay_seconds: float = 0
    max_attempts: int = 3
    requires_network: bool = False
    requires_wifi: bool = False
    requires_charging: bool = False
    battery_not_low: bool = False
    tag: str | None = None
    backoff_seconds: int = 10
    backoff_policy: Literal["linear", "exponential"] = "exponential"

    def arguments(self) -> dict:
        delay = self.delay_seconds
        if type(delay) not in (int, float) or not 0 <= delay < 2**63 / 1000 or not isfinite(delay):
            raise ValueError("delay_seconds must fit a nonnegative millisecond delay")
        if type(self.max_attempts) is not int or not 1 <= self.max_attempts <= 2147483647:
            raise ValueError("max_attempts must be a positive 32-bit integer")
        if self.payload is not None and not isinstance(self.payload, dict):
            raise TypeError("payload must be a dictionary")
        options = {}
        if self.tag is not None:
            if not isinstance(self.tag, str) or not self.tag.strip() or len(self.tag) > 160:
                raise ValueError("Invalid tag")
            options["tag"] = self.tag
        if type(self.backoff_seconds) is not int or not 10 <= self.backoff_seconds <= 18000:
            raise ValueError("Backoff must be 10–18000 seconds")
        if self.backoff_policy not in ("linear", "exponential"):
            raise ValueError("Invalid backoff policy")
        if self.backoff_seconds != 10 or self.backoff_policy != "exponential":
            options.update(backoff=self.backoff_seconds, linear=self.backoff_policy == "linear")
        for key, value in (("wifi", self.requires_wifi), ("charging", self.requires_charging),
                           ("battery", self.battery_not_low), ("network", self.requires_network)):
            if type(value) is not bool:
                raise TypeError(f"{key} must be a bool")
            if value or key == "network":
                options[key] = value
        handler = handler_name(self.handler)
        payload = json.dumps(self.payload or {}, allow_nan=False)
        if json.loads(payload) != (self.payload or {}):
            raise ValueError("payload must round-trip as JSON with string keys")
        if len(payload) + len(handler.encode("utf-8")) > 9 * 1024:
            raise ValueError("WorkManager handler and JSON exceed 9 KiB")
        return dict(handler=handler, payload=payload,
                    delay_ms=round(delay * 1000), attempts=self.max_attempts, **options)


def handler_name(handler) -> str:
    if inspect.isgeneratorfunction(handler) or inspect.isasyncgenfunction(handler):
        raise ValueError("Workers must not yield")
    name = handler if isinstance(handler, str) else (
        f"{handler.__module__}:{handler.__qualname__}" if inspect.isfunction(handler) else ""
    )
    if not re.fullmatch(r"[a-zA-Z_]\w*(?:\.[a-zA-Z_]\w*)*:[a-zA-Z_]\w*", name):
        raise ValueError("Use an importable module:function")
    if name.startswith("__main__:"):
        raise ValueError("Define workers in an importable module outside __main__")
    return name


def runtime_context():
    entry = getattr(sys.modules["__main__"], "__file__", None)
    if not entry:
        raise RuntimeError("Persistent work requires a packaged Android app")
    return {
        "entry": str(Path(entry).resolve()),
        "cwd": os.getcwd(),
        "environment": {key: value for key, value in os.environ.items() if key in {
            "FLET_APP_STORAGE_DATA", "FLET_APP_STORAGE_CACHE", "FLET_APP_STORAGE_TEMP",
            "FLET_ASSETS_DIR", "CRYPTOGRAPHY_OPENSSL_NO_LEGACY", "OPENBLAS_NUM_THREADS",
        }},
    }


def run_worker():
    try:
        job = json.loads(os.environ["FLET_PYTHON_WORK"])
        if job.get("handshake"):
            _report("ready", "1")
        module, function = handler_name(job["handler"]).split(":")
        item = WorkItem(job["id"], job["attempt"], json.loads(job["payload"]))
        result = getattr(import_module(module), function)(item)
        if inspect.isawaitable(result):
            result = asyncio.run(result)
        if inspect.isgenerator(result) or inspect.isasyncgen(result):
            raise TypeError("Worker returned a generator")
        outcome = "success"
    except RetryWork:
        outcome = "retry"
    except Exception:
        import traceback
        traceback.print_exc()
        outcome = "failure"
    path = Path(os.environ["FLET_PYTHON_WORK_RESULT"])
    temporary = path.with_suffix(".tmp")
    temporary.write_text(outcome, encoding="ascii")
    temporary.replace(path)

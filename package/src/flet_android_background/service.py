from collections.abc import Iterable
from typing import Literal

import flet as ft
import json

from .jobs import AndroidEvent, Handler, WorkSpec, WorkState, handler_name, runtime_context


class _Scheduling:
    async def enqueue_work(self, handler: Handler, payload: dict | None = None, *, delay_seconds: float = 0,
                           requires_network: bool = False, max_attempts: int = 3, unique_name: str | None = None,
                           requires_wifi: bool = False, requires_charging: bool = False,
                           battery_not_low: bool = False, tag=None, replace=False,
                           backoff_seconds=10, backoff_policy="exponential") -> str:
        """Queue handler(WorkItem). Return its ID."""
        spec = WorkSpec(handler, payload, delay_seconds=delay_seconds, max_attempts=max_attempts,
                        requires_network=requires_network, requires_wifi=requires_wifi,
                        requires_charging=requires_charging, battery_not_low=battery_not_low, tag=tag,
                        backoff_seconds=backoff_seconds, backoff_policy=backoff_policy)
        return await self.submit(spec, unique_name=unique_name, replace=replace)

    async def submit(self, spec: WorkSpec, *, unique_name: str | None = None, replace=False) -> str:
        options = spec.arguments()
        if replace:
            if not unique_name or replace is not True:
                raise ValueError("Replacement requires a unique name")
            options["replace"] = True
        if unique_name is not None:
            options["unique"] = _name(unique_name)
        return await self._call("enqueue_work", **options, runtime=runtime_context())

    async def enqueue_chain(self, steps: Iterable[WorkSpec | dict], *, unique_name: str | None = None) -> list[str]:
        jobs = [(WorkSpec(**step) if isinstance(step, dict) else step).arguments() for step in steps]
        if not jobs:
            raise ValueError("Empty chain")
        return await self._call("enqueue_chain", steps=jobs, runtime=runtime_context(),
                                unique=_name(unique_name) if unique_name is not None else None)

    async def on_android_event(self, event: AndroidEvent, handler: Handler | None, payload: dict | None = None) -> None:
        if event not in ("boot", "time_changed", "timezone_changed", "locale_changed"):
            raise ValueError("Unsupported Android event")
        if payload is not None and not isinstance(payload, dict):
            raise TypeError("payload must be a dictionary")
        spec = WorkSpec(handler, payload).arguments() if handler is not None else {}
        await self._call("android_event", event=event, runtime=runtime_context(),
                                handler=spec.get("handler"), payload=spec.get("payload", "{}"))

    async def schedule_calendar(self, name: str, handler: Handler, payload: dict | None = None, *,
                                hour: int, minute: int,
                                timezone: str, weekdays: Iterable[int] = range(7),
                                missed: Literal["run_once", "skip"] = "run_once",
                                grace_seconds: int = 900, max_attempts: int = 3) -> str:
        """Skip DST gaps and use the first instant of repeated local times."""
        days = list(weekdays)
        if not days or any(type(d) is not int or d not in range(7) for d in days):
            raise ValueError("weekdays must use Monday=0 through Sunday=6")
        if type(hour) is not int or hour not in range(24) or type(minute) is not int or minute not in range(60):
            raise ValueError("Invalid local time")
        if not isinstance(timezone, str) or not timezone or len(timezone) > 128:
            raise ValueError("Specify an IANA timezone")
        if missed not in ("skip", "run_once") or type(grace_seconds) is not int or not 0 <= grace_seconds <= 86400:
            raise ValueError("Invalid missed job policy or grace period")
        return await self._call("calendar", name=_name(name), hour=hour, minute=minute,
                                zone=timezone, days=sorted(set(days)), missed=missed,
                                grace=grace_seconds, runtime=runtime_context(),
                                **WorkSpec(handler, payload, max_attempts=max_attempts).arguments())

    async def cancel_calendar(self, name: str) -> None:
        await self._call("cancel_calendar", name=_name(name))

    async def background_doctor(self) -> dict:
        return await self._call("background_doctor", runtime=runtime_context())

    async def work_state(self, work_id: str) -> WorkState | None:
        return await self._call("work_state", id=work_id)

    async def find_work(self, *, name=None, tag=None, work_id=None):
        keys = {k: _name(v) for k, v in (("name", name), ("tag", tag), ("id", work_id)) if v is not None}
        if len(keys) != 1:
            raise ValueError("Provide one work selector")
        rows = await self._call("find_work", **keys)
        for row in rows:
            if row.get("result") is not None:
                row["result"] = json.loads(row["result"])
        return rows

    async def cancel_matching(self, *, name=None, tag=None):
        if (name is None) == (tag is None):
            raise ValueError("Provide a name or tag")
        await self._call("cancel_matching", **({"name": _name(name)} if name is not None else {"tag": _name(tag)}))

    async def cancel_work(self, work_id: str) -> None:
        await self._call("cancel_work", id=work_id)

    async def configure_notification_work(self, handler, action_ids, dismissals=False):
        if isinstance(action_ids, (str, bytes)):
            raise ValueError("Pass a collection of action IDs")
        actions = list(action_ids)
        if any(not isinstance(action, str) or not action.strip() for action in actions):
            raise ValueError("Expected nonempty action IDs")
        if type(dismissals) is not bool:
            raise TypeError("dismissals must be a bool")
        return await self._call("notification_work", handler=handler_name(handler) if handler is not None else None,
                                actions=actions, dismissals=dismissals, runtime=runtime_context())


@ft.control("flet_android_background")
class ForegroundService(_Scheduling, ft.Service):
    on_stopped: ft.ControlEventHandler | None = None
    _owner: str | None = None

    async def _call(self, method, **arguments):
        result = await self._invoke_method(method_name=method, arguments=arguments)
        if isinstance(result, dict) and "error" in result:
            raise RuntimeError(result["error"])
        return result

    async def resume_allowed(self, notification_id: int) -> bool:
        return await self._call("resume_allowed", id=notification_id)

    async def request_permissions(self) -> bool:
        return await self._call("permission")

    async def start_foreground_service(self, *, notification_id=1,
                                       title="Background task", body="Running",
                                       enable_wifi_lock: bool = False,
                                       enable_cpu_lock: bool = False,
                                       cpu_lock_timeout: int = 3600):
        """CPU lock expires after 1–21600 seconds and stops the service."""
        if type(notification_id) is not int or not 1 <= notification_id <= 2147483647:
            raise ValueError("notification_id must be a positive 32-bit integer")
        if not isinstance(enable_wifi_lock, bool):
            raise TypeError("enable_wifi_lock must be a bool")
        if not isinstance(enable_cpu_lock, bool):
            raise TypeError("enable_cpu_lock must be a bool")
        if type(cpu_lock_timeout) is not int or not 1 <= cpu_lock_timeout <= 21600:
            raise ValueError("cpu_lock_timeout must be an integer from 1 to 21600 seconds")
        self._owner = await self._call(
            "start", id=notification_id, title=title, body=body,
            enable_wifi_lock=enable_wifi_lock,
            enable_cpu_lock=enable_cpu_lock, cpu_lock_timeout=cpu_lock_timeout,
        )

    async def stop_foreground_service(self):
        await self._call("stop")


def _name(value):
    if not isinstance(value, str) or not value.strip() or len(value) > 160:
        raise ValueError("Expected a nonempty name up to 160 characters")
    return value

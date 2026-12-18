import asyncio
from collections.abc import Awaitable, Callable
from contextvars import ContextVar

from .service import ForegroundService
from .jobs import AndroidEvent, Handler, RetryWork, WorkItem, WorkSpec, WorkState

_cleanup_owner = ContextVar("cleanup_owner", default=None)
Callback = Callable[[], Awaitable[None]]


class BackgroundTask:
    """Run one cooperative task. Process death ends execution without restart."""

    _cleanup_timeout = 5.0

    def __init__(self, service: ForegroundService | None = None):
        self._cleanup = None
        self.error: Exception | None = None
        self._task: asyncio.Task[None] | None = None
        self._work: asyncio.Task[None] | None = None
        self._lock = asyncio.Lock()
        self._session_closed = False
        self._draining = set()
        self._callbacks = set()
        self._cancel_requested = asyncio.Event()
        self._generation = 0
        if service is None:
            self.service = ForegroundService(on_stopped=self._stopped)
        else:
            if isinstance(getattr(service.on_stopped, "__self__", None), BackgroundTask):
                raise ValueError("ForegroundService already belongs to a BackgroundTask")
            self.service = service
            service.on_stopped = self._stopped
            if isinstance(service, ForegroundService) and service.parent is not None:
                service.update()

    @property
    def running(self) -> bool:
        return self._task is not None and not self._task.done()

    async def start(self, work: Callback, *, on_stop: Callback | None = None,
                    **notification) -> bool:
        """Start once after notification permission; duplicates return False."""
        async with self._lock:
            self._check_session()
            if self.running or self._draining:
                return False
            self._generation += 1
            self._cancel_requested = asyncio.Event()
            self.error = None
            starting = asyncio.create_task(self._start_native(notification))
            try:
                failure = await asyncio.shield(starting)
            except asyncio.CancelledError:
                self._task = asyncio.create_task(self._rollback(starting))
                await asyncio.shield(self._task)
                raise
            self._check_session()
            if failure is not None:
                raise failure
            self._work = asyncio.create_task(self._invoke(work))
            self._task = asyncio.create_task(self._run(self._work, on_stop))
            return True

    async def _invoke(self, work: Callback):
        await work()

    async def _start_native(self, notification):
        try:
            await self.service.start_foreground_service(**notification)
        except Exception as exc:
            return exc

    async def _rollback(self, starting):
        try:
            self.error = await starting
            if self.error is None and not self._session_closed:
                await self._stop_native()
        except Exception as exc:
            self.error = exc

    def _track(self, task, *, callback=False):
        pending = self._callbacks if callback else self._draining
        pending.add(task)

        def done(future):
            pending.discard(future)
            if not future.cancelled():
                future.exception()
        task.add_done_callback(done)

    async def _stop_native(self):
        stop = asyncio.create_task(self.service.stop_foreground_service())
        if not (await asyncio.wait({stop}, timeout=self._cleanup_timeout))[0]:
            self._track(stop)
            raise TimeoutError("Native stop pending")
        stop.result()

    async def _run(self, work: asyncio.Task[None], on_stop: Callback | None):
        signal = asyncio.create_task(self._cancel_requested.wait())
        try:
            await asyncio.wait({work, signal}, return_when=asyncio.FIRST_COMPLETED)
            if not work.done() and not (await asyncio.wait({work}, timeout=self._cleanup_timeout))[0]:
                self._track(work)
                raise TimeoutError("Work cancellation pending")
            work.result()
        except asyncio.CancelledError:
            pass
        except Exception as exc:
            self.error = exc
        finally:
            signal.cancel()
            try:
                if on_stop is not None:
                    await self._finish_callback(on_stop)
            except Exception as exc:
                self.error = self.error or exc
            finally:
                try:
                    if not self._session_closed:
                        await self._stop_native()
                except Exception as exc:
                    self.error = self.error or exc

    async def _finish_callback(self, callback):
        async def invoke():
            _cleanup_owner.set((self, self._generation))
            await callback()

        cleanup = self._cleanup = asyncio.create_task(invoke())
        try:
            done, _ = await asyncio.wait({cleanup}, timeout=self._cleanup_timeout)
            if not done:
                raise TimeoutError("on_stop timed out")
            cleanup.result()
        finally:
            if not cleanup.done():
                cleanup.cancel()
                self._track(cleanup, callback=True)
            self._cleanup = None

    async def stop(self) -> None:
        """Cancel work and await cleanup once."""
        await self._stop()

    async def _stop(self, event=None):
        async with self._lock:
            caller = _cleanup_owner.get()
            if caller is not None and caller[0] is self and (
                caller[1] != self._generation or self._cleanup is not None
            ):
                return
            if event is not None and event.data != self.service._owner:
                return
            supervisor = self._task
            if not self.running or asyncio.current_task() in (supervisor, self._cleanup):
                return
            self._cancel_requested.set()
            if self._work is not None and not self._work.cancelling():
                self._work.cancel()
            if self._work is asyncio.current_task():
                return
        await asyncio.shield(supervisor)

    def _check_session(self):
        if self._session_closed:
            raise RuntimeError("Flet session closed; create a new BackgroundTask")

    async def on_session_close(self, event=None):
        """Cancel Python work after session loss; native teardown stops the service."""
        self._session_closed = True
        await self.stop()

    async def _stopped(self, event):
        await self._stop(event)


class BackgroundTasks:
    def __init__(self, service=None, **notification):
        self._runner = BackgroundTask(service)
        self.service = self._runner.service
        self._notification = notification
        self._tasks = {}
        self.errors = {}
        self._empty = asyncio.Event()
        self._lock = asyncio.Lock()

    @property
    def error(self):
        return self._runner.error

    @property
    def running(self):
        return tuple(self._tasks)

    async def start(self, name: str, work: Callback) -> bool:
        async with self._lock:
            if name in self._tasks:
                return False
            if not self._tasks:
                await self._runner.stop()
                self._empty.clear()
                ready = asyncio.Event()
                if not await self._runner.start(lambda: self._watch(ready), **self._notification):
                    return False
                starting = asyncio.create_task(ready.wait())
                try:
                    await asyncio.wait((starting, self._runner._task),
                                       return_when=asyncio.FIRST_COMPLETED)
                except asyncio.CancelledError:
                    await self._runner.stop()
                    raise
                finally:
                    starting.cancel()
                if not ready.is_set() or self._runner._work.done():
                    raise RuntimeError("Service stopped before startup")
            elif self._runner._work.cancelling():
                raise RuntimeError("Service is stopping")
            self.errors.pop(name, None)
            task = asyncio.create_task(self._runner._invoke(work))
            self._tasks[name] = task
            task.add_done_callback(lambda done: self._finished(name, done))
            return True

    def _finished(self, name, task):
        if not task.cancelled() and task.exception() is not None:
            self.errors[name] = task.exception()
        self._tasks.pop(name, None)
        if not self._tasks:
            self._empty.set()

    async def _watch(self, ready):
        ready.set()
        try:
            await self._empty.wait()
        finally:
            await self._cancel(tuple(self._tasks.values()))

    async def _cancel(self, tasks, *, name=None):
        current = asyncio.current_task()
        member = current in self._tasks.values()
        pending = []
        for task in tasks:
            if task is current:
                continue
            if not task.cancelling():
                task.cancel()
            elif member:
                continue
            pending.append(task)
        if current in tasks and not current.cancelling():
            current.cancel()
            await asyncio.sleep(0)
        if pending:
            _, remaining = await asyncio.wait(pending, timeout=self._runner._cleanup_timeout)
            if remaining:
                if name is not None:
                    error = TimeoutError(f"Cancellation pending for {name}")
                    self.errors[name] = error
                    raise error
                self._runner.error = TimeoutError("Group cancellation pending")
                self._runner._cancel_requested.set()

    async def stop(self, name=None):
        async with self._lock:
            if name is not None and name not in self._tasks:
                return
            tasks = tuple(self._tasks.values()) if name is None else (self._tasks[name],)
        await self._cancel(tasks, name=name)
        async with self._lock:
            if not self._tasks:
                await self._runner.stop()
                if self.error is not None:
                    raise self.error

    async def on_session_close(self, event=None):
        await self._runner.on_session_close(event)
        await self.stop()

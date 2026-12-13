# flet-android-background

Experimental.

Per-page `BackgroundTask` ends with process. `page.on_close=task.on_session_close`.
`await task.start(work, enable_wifi_lock=True)` holds optional WifiLock until exit. Android 14+ foreground/screen-on. Power-limited. Bundled `WAKE_LOCK`.
`await task.stop()`.

WorkManager `await task.service.enqueue_work("jobs:sync")`.
Prebuild:

```python
from flet_android_background.android import configure_android_project

configure_android_project(path, service_type="dataSync")
```

Timed `dataSync`, `shortService`, `specialUse` (`subtype`).

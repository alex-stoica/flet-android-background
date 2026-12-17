Experimental WorkManager (persistent)

```py
# jobs.py
def sync(item): print(item.payload)
```

`await task.service.enqueue_work("jobs:sync",{"x":1})`

Per-page/process `BackgroundTask`

```py
page.on_close=task.on_session_close
await task.start(work,enable_wifi_lock=True)
await task.stop()
```

WifiLock until exit. Android 14+ foreground/screen-on. Power-limited. Bundled `WAKE_LOCK`.

Prebuild

```py
from flet_android_background import android
android.configure_android_project(path,service_type="dataSync")
```

dataSync/shortService timeouts. specialUse(subtype).

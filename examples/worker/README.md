# Persistent Android work

Package this folder with Flet and `flet-android-background`. Tap **Queue**, close the app, then reopen it and tap **Check**. WorkManager can run after process exit. The 30-second delay is a minimum.

Keep handlers in importable modules. Pass JSON data. Reusing `unique_name` returns the pending job’s ID. Raising `RetryWork` retries with that ID, so make writes safe to repeat. **Cancel** stops pending work without undoing completed writes.

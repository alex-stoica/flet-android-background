package dev.alexstoica.background;

import android.app.ActivityManager;
import android.app.NotificationManager;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;
import androidx.work.WorkManager;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

public final class WorkEvents extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String event;
        switch (intent.getAction()) {
            case Intent.ACTION_BOOT_COMPLETED: event = "boot"; break;
            case Intent.ACTION_TIME_CHANGED: event = "time_changed"; break;
            case Intent.ACTION_TIMEZONE_CHANGED: event = "timezone_changed"; break;
            case Intent.ACTION_LOCALE_CHANGED: event = "locale_changed"; break;
            default: return;
        }
        PendingResult pending = goAsync();
        PersistentWork.queue.execute(() -> {
            try {
                String raw = PersistentWork.preferences(context).getString("event:" + event, null);
                if (raw != null) {
                    JSONObject spec = new JSONObject(raw);
                    String payload = new JSONObject(spec.getString("payload")).put("android_event", event).toString();
                    WorkManager.getInstance(context).enqueue(PersistentWork.worker(
                        PersistentWork.input(spec.getString("handler"), payload, 3)).build()).getResult().get();
                }
            } catch (Exception error) {
                Log.e("FletPythonWork", "Event enqueue failed", error);
            } finally { pending.finish(); }
        });
    }

    static synchronized void record(Context context, String id, int attempt, String state) {
        android.content.SharedPreferences prefs = PersistentWork.preferences(context);
        int next = prefs.getInt("historyOffset", 0);
        prefs.edit().putString("history:" + next, System.currentTimeMillis() + "," + id + "," + attempt + "," + state)
            .putInt("historyOffset", (next + 1) % 64).apply();
    }

    private static synchronized java.util.List<Map<String, Object>> history(Context context) {
        android.content.SharedPreferences prefs = PersistentWork.preferences(context);
        java.util.List<Map<String, Object>> entries = new java.util.ArrayList<>();
        int next = prefs.getInt("historyOffset", 0);
        for (int i = 0; i < 64; i++) {
            String row = prefs.getString("history:" + ((next + i) % 64), null);
            if (row == null) continue;
            String[] fields = row.split(",");
            Map<String, Object> item = new HashMap<>();
            item.put("time_ms", Long.parseLong(fields[0]));
            item.put("id", fields[1]);
            item.put("attempt", Integer.parseInt(fields[2]));
            item.put("state", fields[3]);
            entries.add(item);
        }
        return entries;
    }

    static Map<String, Object> report(Context context) throws Exception {
        Map<String, Object> out = new HashMap<>();
        PowerManager power = context.getSystemService(PowerManager.class);
        BatteryManager battery = context.getSystemService(BatteryManager.class);
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        out.put("history", history(context));
        out.put("sdk", Build.VERSION.SDK_INT);
        out.put("wifi", network != null && network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
        out.put("connected", network != null && network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
        out.put("battery_percent", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        out.put("charging", battery.isCharging());
        out.put("power_save", power.isPowerSaveMode());
        out.put("idle", power.isDeviceIdleMode());
        out.put("battery_optimized", !power.isIgnoringBatteryOptimizations(context.getPackageName()));
        out.put("notifications_enabled", context.getSystemService(NotificationManager.class).areNotificationsEnabled());
        android.content.SharedPreferences runtime = PersistentWork.preferences(context);
        long version = PersistentWork.installTime(context);
        out.put("runtime_configured", runtime.getLong("install", -1) == version);
        out.put("runtime_ready", runtime.getLong("startedVersion", -1) == version);
        out.put("last_python_start", runtime.getLong("lastStart", 0));
        out.put("last_python_success", runtime.getLong("lastSuccess", 0));
        if (Build.VERSION.SDK_INT >= 28) {
            out.put("background_restricted", context.getSystemService(ActivityManager.class).isBackgroundRestricted());
            out.put("standby_bucket", context.getSystemService(UsageStatsManager.class).getAppStandbyBucket());
        }
        return out;
    }
}

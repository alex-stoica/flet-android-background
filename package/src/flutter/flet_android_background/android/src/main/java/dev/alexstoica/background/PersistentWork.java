package dev.alexstoica.background;

import android.content.Context;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import androidx.work.ExistingWorkPolicy;
import androidx.work.WorkContinuation;
import java.util.ArrayList;
import java.util.HashMap;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

final class PersistentWork {
    static final ExecutorService queue = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());

    static void handle(Context context, MethodCall call, MethodChannel.Result result) {
        queue.execute(() -> {
            try {
                Object value = execute(context, call);
                main.post(() -> result.success(value));
            } catch (Exception error) {
                main.post(() -> result.error("persistent_work", error.toString(), null));
            }
        });
    }

    private static Object execute(Context context, MethodCall call) throws Exception {
        SharedPreferences prefs = preferences(context);
        if ("background_doctor".equals(call.method)) {
            if (call.hasArgument("runtime") && call.hasArgument("dispatcher")) register(context, call).commit();
            return WorkEvents.report(context);
        }
        if ("notification_bridge".equals(call.method)) {
            return prefs.edit().putLong("bridge", ((Number)call.argument("handle")).longValue())
                .putLong("bridgeInstall", installTime(context)).commit();
        }
        WorkManager manager = WorkManager.getInstance(context);
        if ("pending_notifications".equals(call.method)) {
            List<String> pending = new ArrayList<>();
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                if (!entry.getKey().startsWith("work-")) continue;
                UUID id = UUID.fromString(entry.getKey().substring(5));
                WorkInfo info = manager.getWorkInfoById(id).get();
                if (info == null || info.getState() == WorkInfo.State.FAILED || prefs.contains("failed:" + id))
                    pending.add((String)entry.getValue());
                else if (info.getState().isFinished()) prefs.edit().remove(entry.getKey()).apply();
            }
            return pending;
        }
        if ("ack_notification".equals(call.method)) {
            String id = call.argument("event_id");
            return id.startsWith("work-") && prefs.edit().remove(id).remove("failed:" + id.substring(5)).commit();
        }
        if ("cancel_calendar".equals(call.method)) {
            CalendarJobs.cancel(context, call.argument("name"));
            return null;
        }
        if ("cancel_matching".equals(call.method) || "find_work".equals(call.method)) {
            String name = call.hasArgument("name") ? "flet:" + call.argument("name") : null;
            String tag = call.hasArgument("tag") ? "flet-tag:" + call.argument("tag") : null;
            if ("cancel_matching".equals(call.method)) {
                if (name != null) manager.cancelUniqueWork(name).getResult().get();
                else manager.cancelAllWorkByTag(tag).getResult().get();
                return null;
            }
            List<WorkInfo> rows = name != null ? manager.getWorkInfosForUniqueWork(name).get()
                : tag != null ? manager.getWorkInfosByTag(tag).get()
                : java.util.Collections.singletonList(manager.getWorkInfoById(UUID.fromString(call.argument("id"))).get());
            List<Map<String,Object>> result = new ArrayList<>();
            for (WorkInfo info : rows) {
                if (info == null) continue;
                Map<String,Object> row = new HashMap<>();
                row.put("id", info.getId().toString());
                row.put("state", info.getState().name());
                row.put("progress", info.getProgress().getInt("percent", -1));
                row.put("result", info.getOutputData().getString("result"));
                row.put("stop_reason", info.getStopReason());
                result.add(row);
            }
            return result;
        }
        if ("cancel_work".equals(call.method) || "work_state".equals(call.method)) {
            UUID id = UUID.fromString(call.argument("id"));
            if ("cancel_work".equals(call.method)) {
                manager.cancelWorkById(id).getResult().get();
                prefs.edit().remove("wait:" + id).apply();
                WorkEvents.record(context, id.toString(), 0, "cancel_requested");
                return null;
            }
            WorkInfo info = manager.getWorkInfoById(id).get();
            return info == null ? null : info.getState().name();
        }
        String handler;
        String payload;
        boolean notification = "dispatch_notification".equals(call.method);
        if (notification) {
            handler = prefs.getString("handler", null);
            if (handler == null) return false;
            JSONObject event = new JSONObject((Map<?, ?>)call.arguments);
            if ("notificationDismissed".equals(event.optString("response_type"))) {
                if (!prefs.getBoolean("dismissals", false)) return false;
            } else {
                JSONArray ids = new JSONArray(prefs.getString("actions", "[]"));
                boolean matched = false;
                for (int i = 0; i < ids.length(); i++) {
                    if (ids.getString(i).equals(event.optString("action_id"))) matched = true;
                }
                if (!matched) return false;
            }
            payload = event.toString();
        } else {
            handler = call.argument("handler");
            SharedPreferences.Editor edit = register(context, call);
            if ("notification_work".equals(call.method)) {
                edit.putString("handler", handler)
                    .putString("actions", new JSONArray((List<?>)call.argument("actions")).toString())
                    .putBoolean("dismissals", Boolean.TRUE.equals(call.argument("dismissals")));
            }
            if (!edit.commit()) throw new IllegalStateException("Could not save worker configuration");
            if ("notification_work".equals(call.method)) return null;
            if ("android_event".equals(call.method)) {
                String event = call.argument("event");
                String value = handler == null ? null : new JSONObject().put("handler", handler)
                    .put("payload", (String)call.argument("payload")).toString();
                if (!prefs.edit().putString("event:" + event, value).commit())
                    throw new IllegalStateException("Cannot save event");
                return null;
            }
            if ("calendar".equals(call.method)) return CalendarJobs.schedule(context, call);
            if ("enqueue_chain".equals(call.method)) {
                List<OneTimeWorkRequest> chain = new ArrayList<>();
                List<Map<String, Object>> steps = call.argument("steps");
                for (Map<String, Object> step : steps) {
                    chain.add(request(new JSONObject(step)).addTag("step:" + chain.size()).build());
                }
                return enqueue(manager, chain, call.argument("unique"), false);
            }
            payload = call.argument("payload");
        }
        if (notification) {
            UUID id = UUID.randomUUID();
            String key = "work-" + id;
            payload = new JSONObject(payload).put("event_id", key).toString();
            OneTimeWorkRequest.Builder builder = worker(input(handler, payload, 3)
                .putBoolean("notification", true)).setId(id);
            if (Build.VERSION.SDK_INT >= 31) builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
            OneTimeWorkRequest request = builder.build();
            if (!prefs.edit().putString(key, payload).commit()) return false;
            try {
                manager.enqueue(request).getResult().get();
            } catch (Exception error) {
                prefs.edit().remove(key).commit();
                throw error;
            }
            return true;
        }
        OneTimeWorkRequest work = request(new JSONObject((Map<?, ?>)call.arguments)).addTag("step:0").build();
        return enqueue(manager, java.util.Collections.singletonList(work), call.argument("unique"), Boolean.TRUE.equals(call.argument("replace"))).get(0);
    }

    private static SharedPreferences.Editor register(Context context, MethodCall call) throws Exception {
        return preferences(context).edit()
            .putString("runtime", new JSONObject((Map<?, ?>)call.argument("runtime")).toString())
            .putLong("dispatcher", ((Number)call.argument("dispatcher")).longValue())
            .putLong("install", installTime(context));
    }

    static Data.Builder input(String handler, String payload, int attempts) {
        return new Data.Builder().putString("handler", handler).putString("payload", payload)
            .putInt("attempts", attempts);
    }

    static OneTimeWorkRequest.Builder worker(Data.Builder input) {
        return new OneTimeWorkRequest.Builder(PythonWorker.class).setInputData(input.build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS);
    }

    private static OneTimeWorkRequest.Builder request(JSONObject args) throws Exception {
        Constraints.Builder rules = new Constraints.Builder()
            .setRequiresCharging(args.optBoolean("charging"))
            .setRequiresBatteryNotLow(args.optBoolean("battery"));
        if (args.optBoolean("wifi")) {
            if (Build.VERSION.SDK_INT < 28) throw new IllegalArgumentException("Wi-Fi requires Android 9+");
            rules.setRequiredNetworkRequest(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), NetworkType.CONNECTED);
        } else if (args.optBoolean("network")) {
            rules.setRequiredNetworkType(NetworkType.CONNECTED);
        }
        OneTimeWorkRequest.Builder builder = worker(input(args.getString("handler"), args.getString("payload"), args.getInt("attempts")));
        if (args.has("tag")) builder.addTag("flet-tag:" + args.getString("tag"));
        if (args.has("backoff")) builder.setBackoffCriteria(args.optBoolean("linear") ? BackoffPolicy.LINEAR :
            BackoffPolicy.EXPONENTIAL, args.getLong("backoff"), TimeUnit.SECONDS);
        return builder
            .setInitialDelay(args.getLong("delay_ms"), TimeUnit.MILLISECONDS).setConstraints(rules.build());
    }

    private static List<String> enqueue(WorkManager manager, List<OneTimeWorkRequest> jobs,
                                        String name, boolean replace) throws Exception {
        List<String> ids = new ArrayList<>();
        if (name != null) {
            name = "flet:" + name;
            List<WorkInfo> existing = manager.getWorkInfosForUniqueWork(name).get();
            boolean active = false;
            Map<Integer, String> steps = new HashMap<>();
            for (WorkInfo info : existing) {
                if (!info.getState().isFinished()) active = true;
                for (String tag : info.getTags()) {
                    if (tag.startsWith("step:")) steps.put(Integer.parseInt(tag.substring(5)), info.getId().toString());
                }
            }
            if (active && !replace) {
                if (steps.size() != jobs.size()) throw new IllegalArgumentException("Name has a different chain length");
                for (int i = 0; i < jobs.size(); i++) ids.add(steps.get(i));
                return ids;
            }
        }
        WorkContinuation chain = name == null ? manager.beginWith(jobs.get(0))
            : manager.beginUniqueWork(name, replace ? ExistingWorkPolicy.REPLACE : ExistingWorkPolicy.KEEP, jobs.get(0));
        for (int i = 1; i < jobs.size(); i++) chain = chain.then(jobs.get(i));
        chain.enqueue().getResult().get();
        for (OneTimeWorkRequest job : jobs) ids.add(job.getId().toString());
        return ids;
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("flet_persistent_work", Context.MODE_PRIVATE);
    }

    static long installTime(Context context) throws Exception {
        return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
    }
}

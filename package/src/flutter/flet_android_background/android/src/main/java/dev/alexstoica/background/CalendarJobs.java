package dev.alexstoica.background;

import android.content.Context;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import io.flutter.plugin.common.MethodCall;
import java.util.Arrays;
import java.util.Calendar;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

final class CalendarJobs {
    static synchronized String schedule(Context context, MethodCall call) throws Exception {
        JSONObject spec = new JSONObject();
        for (String key : new String[]{"zone", "days", "hour", "minute", "missed", "grace", "name"})
            spec.put(key, (Object)call.argument(key));
        spec.put("days", new JSONArray((java.util.List<?>)call.argument("days")));
        String key = "calendar:" + spec.getString("name");
        String generation = UUID.randomUUID().toString();
        Data data = PersistentWork.input(call.argument("handler"), call.argument("payload"), call.argument("attempts"))
            .putString("calendar", spec.toString()).putString("generation", generation).build();
        String id = enqueue(context, spec, data, System.currentTimeMillis());
        String old = PersistentWork.preferences(context).getString(key, null);
        save(context, key, generation);
        if (old != null) cancelGeneration(context, old);
        return id;
    }

    static synchronized void cancel(Context context, String name) throws Exception {
        String key = "calendar:" + name;
        String old = PersistentWork.preferences(context).getString(key, null);
        save(context, key, null);
        if (old != null) cancelGeneration(context, old);
    }

    private static void save(Context context, String key, String generation) {
        if (!PersistentWork.preferences(context).edit().putString(key, generation)
                .remove("advanced:" + key).remove("allowed:" + key).commit())
            throw new IllegalStateException("Could not save calendar");
    }

    private static void cancelGeneration(Context context, String generation) throws Exception {
        WorkManager.getInstance(context).cancelAllWorkByTag("calendar:" + generation).getResult().get();
    }

    static synchronized boolean advance(Context context, Data data) throws Exception {
        String raw = data.getString("calendar");
        if (raw == null) return true;
        JSONObject spec = new JSONObject(raw);
        String generation = PersistentWork.preferences(context).getString("calendar:" + spec.getString("name"), null);
        if (!data.getString("generation").equals(generation)) return false;
        long now = System.currentTimeMillis();
        long due = data.getLong("due", 0);
        String marker = "advanced:calendar:" + spec.getString("name");
        android.content.SharedPreferences prefs = PersistentWork.preferences(context);
        String decision = "allowed:calendar:" + spec.getString("name");
        boolean allowed = !"skip".equals(spec.getString("missed")) || now - due <= spec.getLong("grace") * 1000;
        long advanced = prefs.getLong(marker, -1);
        if (advanced >= due) return replay(advanced, due, prefs.getBoolean(decision, allowed));
        enqueue(context, spec, data, Math.max(now, due));
        if (!prefs.edit().putLong(marker, due).putBoolean(decision, allowed).commit())
            throw new IllegalStateException("Cannot record calendar advance");
        return allowed;
    }

    static boolean replay(long advanced, long due, boolean allowed) {
        return advanced == due && allowed;
    }

    private static String enqueue(Context context, JSONObject spec, Data data, long after) throws Exception {
        long due = next(spec, after);
        String tag = "calendar:" + data.getString("generation");
        OneTimeWorkRequest request = PersistentWork.worker(new Data.Builder().putAll(data).putLong("due", due))
            .setInitialDelay(Math.max(0, due - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
            .addTag(tag).build();
        WorkManager.getInstance(context).enqueueUniqueWork(tag + ":" + due, ExistingWorkPolicy.KEEP, request)
            .getResult().get();
        return request.getId().toString();
    }

    static long next(JSONObject spec, long after) throws Exception {
        JSONArray days = spec.getJSONArray("days");
        int weekdays = 0;
        for (int i = 0; i < days.length(); i++) {
            int day = days.getInt(i);
            if (day < 0 || day > 6) throw new IllegalArgumentException("Invalid weekday");
            weekdays |= 1 << day;
        }
        return next(spec.getString("zone"), spec.getInt("hour"), spec.getInt("minute"), weekdays, after);
    }

    static long next(String zone, int hour, int minute, int weekdays, long after) {
        if (!Arrays.asList(TimeZone.getAvailableIDs()).contains(zone)) throw new IllegalArgumentException("Invalid timezone");
        TimeZone tz = TimeZone.getTimeZone(zone);
        Calendar wall = Calendar.getInstance(TimeZone.getTimeZone("UTC"), java.util.Locale.US);
        wall.setTimeInMillis(after + tz.getOffset(after));
        wall.set(Calendar.HOUR_OF_DAY, hour);
        wall.set(Calendar.MINUTE, minute);
        wall.set(Calendar.SECOND, 0);
        wall.set(Calendar.MILLISECOND, 0);
        long day = TimeUnit.DAYS.toMillis(1);
        for (int i = 0; i <= 14; i++, wall.add(Calendar.DATE, 1)) {
            int weekday = (wall.get(Calendar.DAY_OF_WEEK) + 5) % 7;
            if ((weekdays & (1 << weekday)) == 0) continue;
            long local = wall.getTimeInMillis();
            long first = Long.MAX_VALUE;
            for (long sample : new long[]{local - day, local, local + day}) {
                long instant = local - tz.getOffset(sample);
                if (instant + tz.getOffset(instant) == local) first = Math.min(first, instant);
            }
            if (first != Long.MAX_VALUE && first > after) return first;
        }
        throw new IllegalArgumentException("No matching weekday");
    }
}

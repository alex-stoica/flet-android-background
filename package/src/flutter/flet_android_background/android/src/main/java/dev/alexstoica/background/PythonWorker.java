package dev.alexstoica.background;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

public final class PythonWorker extends Worker {
    private static final ReentrantLock slot = new ReentrantLock(true);
    private final CountDownLatch finished = new CountDownLatch(1);
    private final CountDownLatch dead = new CountDownLatch(1);
    private volatile String outcome = "retry";

    public PythonWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    @Override public void onStopped() { finished.countDown(); }

    @NonNull @Override public Result doWork() {
        Context context = getApplicationContext();
        SharedPreferences prefs = PersistentWork.preferences(context);
        String id = getId().toString();
        int limit = getInputData().getInt("attempts", 3);
        int waits = prefs.getInt("wait:" + id, 0);
        int attempt = Math.max(1, getRunAttemptCount() + 1 - waits);
        boolean notification = getInputData().getBoolean("notification", false);
        try {
            if (!CalendarJobs.advance(context, getInputData())) {
                prefs.edit().remove("wait:" + id).apply();
                WorkEvents.record(context, id, attempt, "skipped");
                return Result.success();
            }
            if (attempt <= limit) {
                if (!slot.tryLock(2, TimeUnit.SECONDS)) {
                    prefs.edit().putInt("wait:" + id, waits + 1).commit();
                    WorkEvents.record(context, id, attempt, "busy");
                    return Result.retry();
                }
                try {
                    if (!isStopped()) {
                        WorkEvents.record(context, id, attempt, "started");
                        runBound(attempt);
                    }
                } finally { slot.unlock(); }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            Log.e("FletPythonWork", "Worker startup failed", error);
        }
        if (isStopped()) {
            WorkEvents.record(context, id, attempt, "stopped");
            return Result.retry();
        }
        if ("success".equals(outcome)) {
            SharedPreferences.Editor edit = prefs.edit().remove("wait:" + id);
            if (notification) edit.remove("work-" + id);
            edit.commit();
            WorkEvents.record(context, id, attempt, "success");
            return Result.success();
        }
        if (shouldRetry(outcome, notification, attempt, limit)) {
            WorkEvents.record(context, id, attempt, "retry");
            return Result.retry();
        }
        prefs.edit().remove("wait:" + id).apply();
        WorkEvents.record(context, id, attempt, "failed");
        if (notification) {
            prefs.edit().putBoolean("failed:" + id, true).commit();
            BackgroundPlugin.replay();
        }
        return Result.failure();
    }

    static boolean shouldRetry(String outcome, boolean notification, int attempt, int limit) {
        return attempt < limit && !"success".equals(outcome) && (notification || "retry".equals(outcome));
    }

    private void runBound(int attempt) throws Exception {
        Context context = getApplicationContext();
        SharedPreferences prefs = PersistentWork.preferences(context);
        long install = PersistentWork.installTime(context);
        boolean refresh = prefs.getLong("install", -1) != install;
        Bundle job = new Bundle();
        job.putString("handler", getInputData().getString("handler"));
        job.putString("payload", getInputData().getString("payload"));
        job.putString("id", getId().toString());
        job.putInt("attempt", attempt);
        job.putBoolean("refresh", refresh);
        job.putString("runtime", prefs.getString("runtime", null));
        job.putLong("dispatcher", prefs.getLong("dispatcher", 0));
        if (prefs.contains("bridge"))
            job.putLong("bridge", prefs.getLong("bridge", 0));
        Messenger reply = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            if (refresh && message.getData().getBoolean("ready"))
                prefs.edit().putLong("install", install).commit();
            outcome = message.getData().getString("outcome", "failure");
            finished.countDown();
            return true;
        }));
        ServiceConnection connection = new ServiceConnection() {
            public void onServiceConnected(ComponentName name, IBinder binder) {
                try {
                    binder.linkToDeath(() -> { dead.countDown(); finished.countDown(); }, 0);
                    Message request = Message.obtain();
                    request.setData(job);
                    request.replyTo = reply;
                    new Messenger(binder).send(request);
                } catch (android.os.RemoteException e) { finished.countDown(); }
            }
            public void onServiceDisconnected(ComponentName name) { finished.countDown(); }
            public void onBindingDied(ComponentName name) { finished.countDown(); }
            public void onNullBinding(ComponentName name) { finished.countDown(); }
        };
        if (!context.bindService(new Intent(context, PythonJobService.class), connection, Context.BIND_AUTO_CREATE)) return;
        try { finished.await(9, TimeUnit.MINUTES); }
        finally {
            context.unbindService(connection);
            dead.await(5, TimeUnit.SECONDS);
        }
    }
}

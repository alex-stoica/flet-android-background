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
import java.io.File;
import java.io.BufferedReader;
import java.io.FileReader;
import androidx.work.Data;
import java.util.concurrent.locks.ReentrantLock;

public final class PythonWorker extends Worker {
    private static final ReentrantLock slot = new ReentrantLock(true);
    private final CountDownLatch finished = new CountDownLatch(1);
    private final CountDownLatch dead = new CountDownLatch(1);
    private volatile Thread waiting;
    private volatile String outcome = "retry";
    private Data output = Data.EMPTY;
    private final CountDownLatch connected = new CountDownLatch(1);

    public PythonWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    @Override public void onStopped() {
        connected.countDown();
        finished.countDown();
        synchronized (this) {
            if (waiting != null) waiting.interrupt();
        }
    }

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
                synchronized (this) {
                    if (isStopped()) return Result.retry();
                    waiting = Thread.currentThread();
                }
                try {
                    slot.lockInterruptibly();
                } finally {
                    synchronized (this) { waiting = null; }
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
            prefs.edit().putLong("lastSuccess", System.currentTimeMillis()).apply();
            WorkEvents.record(context, id, attempt, "success");
            return Result.success(output);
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
        String fileName = "flet-worker-" + getId() + "-" + System.nanoTime();
        File marker = new File(context.getCacheDir(), fileName + ".ready");
        File progress = new File(context.getCacheDir(), fileName + ".progress");
        File result = new File(context.getCacheDir(), fileName + ".output");
        job.putString("resultName", fileName);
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
                connected.countDown();
                if (isStopped()) return;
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
        boolean bound = false;
        try {
            bound = context.bindService(new Intent(context, PythonJobService.class), connection, Context.BIND_AUTO_CREATE);
            if (!bound || !connected.await(10, TimeUnit.SECONDS) || isStopped()) return;
            long deadline = android.os.SystemClock.elapsedRealtime() + 60000;
            boolean ready = false;
            int last = -1;
            do {
                if (!ready && marker.exists()) {
                    ready = true;
                    prefs.edit().putLong("startedVersion", install).putLong("lastStart", System.currentTimeMillis()).apply();
                    deadline = android.os.SystemClock.elapsedRealtime() + 480000;
                }
                if (progress.exists()) {
                    int percent = Integer.parseInt(read(progress));
                    if (percent != last) setProgressAsync(new Data.Builder().putInt("percent", percent).build());
                    last = percent;
                }
                if (finished.getCount() == 0) break;
                if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                    WorkEvents.record(context, getId().toString(), attempt, ready ? "execution_timeout" : "startup_timeout");
                    return;
                }
                finished.await(250, TimeUnit.MILLISECONDS);
            } while (true);
            if ("success".equals(outcome) && result.exists())
                output = new Data.Builder().putString("result", read(result)).build();
        } finally {
            try { context.unbindService(connection); } catch (IllegalArgumentException ignored) {}
            if (bound && connected.getCount() == 0) dead.await(5, TimeUnit.SECONDS);
            for (File file : new File[]{marker, progress, result}) {
                file.delete();
                new File(file + ".tmp").delete();
            }
        }
    }

    private static String read(File path) throws java.io.IOException {
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            return reader.readLine();
        }
    }
}

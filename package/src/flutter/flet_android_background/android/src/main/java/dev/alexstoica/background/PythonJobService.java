package dev.alexstoica.background;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.util.Log;
import io.flutter.FlutterInjector;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.embedding.engine.dart.DartExecutor;
import io.flutter.embedding.engine.loader.FlutterLoader;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.view.FlutterCallbackInformation;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

public final class PythonJobService extends Service {
    private boolean started;
    private File resultFile;
    private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), request -> {
        Messenger client = request.replyTo;
        if (started) { reply(client, "retry", false); return true; }
        started = true;
        try {
            Bundle args = request.getData();
            FlutterLoader loader = FlutterInjector.instance().flutterLoader();
            loader.startInitialization(this);
            loader.ensureInitializationComplete(this, null);
            FlutterEngine engine = new FlutterEngine(this);
            FlutterCallbackInformation callback = FlutterCallbackInformation.lookupCallbackInformation(args.getLong("dispatcher"));
            if (callback == null || !"pythonWorkMain".equals(callback.callbackName)) throw new IllegalStateException("Missing Python dispatcher");
            Map<String, Object> job = new HashMap<>();
            for (String key : new String[]{"runtime", "handler", "id", "payload"}) job.put(key, args.getString(key));
            job.put("attempt", args.getInt("attempt"));
            long handle = args.getLong("bridge");
            FlutterCallbackInformation bridge = handle == 0 ? null : FlutterCallbackInformation.lookupCallbackInformation(handle);
            job.put("bridge", bridge != null && "workerNotifications".equals(bridge.callbackName) ? handle : 0L);
            job.put("refresh", args.getBoolean("refresh"));
            resultFile = new File(getCacheDir(), "flet-worker-" + args.getString("id") + "-" + args.getInt("attempt") + "-" + System.nanoTime());
            job.put("result", resultFile.getAbsolutePath());
            new MethodChannel(engine.getDartExecutor().getBinaryMessenger(), "flet_android_background/worker")
                .setMethodCallHandler((call, result) -> {
                    if ("job".equals(call.method)) result.success(job);
                    else if ("finished".equals(call.method)) {
                        result.success(null);
                        reply(client, (String)call.arguments, true);
                    } else result.notImplemented();
                });
            engine.getDartExecutor().executeDartCallback(new DartExecutor.DartCallback(getAssets(), loader.findAppBundlePath(), callback));
        } catch (Exception error) {
            Log.e("FletPythonWork", "Cannot start Python dispatcher", error);
            reply(client, "retry", false);
        }
        return true;
    }));

    private static void reply(Messenger client, String outcome, boolean ready) {
        Bundle data = new Bundle();
        data.putString("outcome", outcome);
        data.putBoolean("ready", ready && "success".equals(outcome));
        Message message = Message.obtain();
        message.setData(data);
        try { client.send(message); } catch (android.os.RemoteException ignored) {}
    }

    @Override public IBinder onBind(Intent intent) { return inbox.getBinder(); }

    @Override public boolean onUnbind(Intent intent) {
        if (resultFile != null) resultFile.delete();
        new File(getCacheDir(), "flet-notify-" + Process.myPid()).delete();
        Process.killProcess(Process.myPid());
        return false;
    }
}

package com.tagtracker.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Thief mode: asks Google for ONE tag's location every 1 or 2 minutes to record a stolen item's
 * route. A foreground service, because WorkManager cannot run more often than every 15 minutes.
 */
public class ThiefService extends Service {
    static final String ACTION_STOP = "com.tagtracker.app.THIEF_STOP";
    private static final int ID = 3;
    private static final long MAX_MS = 24 * 60 * 60 * 1000L; // don't drain the battery forever

    private ScheduledExecutorService loop;
    private PowerManager.WakeLock wake;
    private volatile int generation;
    private int failures;

    /** Id of the followed tag, or "" when Thief mode is off. */
    static String tag(Context ctx) {
        return TagApp.prefs(ctx).getString(TagApp.KEY_THIEF_ID, "");
    }

    static void start(Context ctx, String deviceId, String name, int seconds) {
        TagApp.prefs(ctx).edit()
                .putString(TagApp.KEY_THIEF_ID, deviceId)
                .putString(TagApp.KEY_THIEF_NAME, name)
                .putInt(TagApp.KEY_THIEF_SECONDS, seconds)
                .putLong(TagApp.KEY_THIEF_SINCE, System.currentTimeMillis())
                .apply();
        launch(ctx);
    }

    static void stop(Context ctx) {
        TagApp.prefs(ctx).edit().remove(TagApp.KEY_THIEF_ID).apply();
        ctx.stopService(new Intent(ctx, ThiefService.class));
    }

    /** After a phone restart the mode is still on but the service is gone: start it again. */
    static void resumeIfNeeded(Context ctx) {
        if (!tag(ctx).isEmpty()) launch(ctx);
    }

    private static void launch(Context ctx) {
        Intent i = new Intent(ctx, ThiefService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stop(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        SharedPreferences p = TagApp.prefs(this);
        String id = tag(this);
        String name = p.getString(TagApp.KEY_THIEF_NAME, "Tag");
        Notification n = Notify.thief(this, name, "Starting…");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(ID, n);
        }
        if (id.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (wake == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TagTracker:thief");
            wake.setReferenceCounted(false);
        }
        wake.acquire(MAX_MS);
        if (loop == null) loop = Executors.newSingleThreadScheduledExecutor();
        final int mine = ++generation; // a restart or another tag makes the old chain end
        failures = 0;
        loop.execute(() -> step(mine, id, name));
        return START_STICKY;
    }

    private void step(int mine, String id, String name) {
        if (mine != generation || !id.equals(tag(this))) return;
        SharedPreferences p = TagApp.prefs(this);
        if (System.currentTimeMillis() - p.getLong(TagApp.KEY_THIEF_SINCE, 0) > MAX_MS) {
            stop(this);
            return;
        }
        int seconds = p.getInt(TagApp.KEY_THIEF_SECONDS, 120);
        long wait = seconds;
        String text;
        try {
            JSONObject r = new JSONObject(
                    TagApp.py(this).callAttr("thief_step", id, seconds, failures).toString());
            wait = r.getLong("wait");
            failures = r.getInt("failures");
            text = r.getString("status");
        } catch (Throwable e) {
            text = "Check failed, will retry: " + e.getMessage();
        }
        if (mine != generation || !id.equals(tag(this))) return; // stopped while we were waiting
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        String when = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                .format(new java.util.Date());
        try {
            nm.notify(ID, Notify.thief(this, name, when + " · " + text));
            loop.schedule(() -> step(mine, id, name), wait, TimeUnit.SECONDS);
        } catch (RuntimeException ignored) {
            // the service was shut down in the meantime
        }
    }

    @Override
    public void onDestroy() {
        generation++;
        if (loop != null) loop.shutdownNow();
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }
}

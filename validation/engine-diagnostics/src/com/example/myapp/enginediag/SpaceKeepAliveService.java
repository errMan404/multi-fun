package com.example.myapp.enginediag;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Foreground service running in :black that keeps the BlackBox service process and
 * every currently active game slot (:p0..:p9) at PERCEPTIBLE_APP_ADJ (200) via
 * BIND_IMPORTANT service bindings, preventing Android's 5-minute background CPU killer
 * from terminating live background game spaces.
 */
public final class SpaceKeepAliveService extends Service {
    private static final String TAG = "SpaceKeepAlive";
    private static final String CHANNEL_ID = "space_keep_alive";
    private static final int NOTIFICATION_ID = 46201;
    private static final int MAX_SLOTS = 10;
    private static final long POLL_MS = 5000L;

    private static final String STATE_FILE = "space-keepalive.bin";
    private static final String SUSPEND_FILE = "space-keepalive-suspend.flag";

    private static final String ACTION_SYNC = "com.example.myapp.enginediag.KEEP_ALIVE_SYNC";
    private static final String ACTION_SUSPEND = "com.example.myapp.enginediag.KEEP_ALIVE_SUSPEND";
    private static final String ACTION_STOP = "com.example.myapp.enginediag.KEEP_ALIVE_STOP";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<Integer, SlotBinding> bindings = new HashMap<>();
    private boolean foregroundStarted;
    private int lastProtectedCount = -1;

    private final Runnable pollTask = new Runnable() {
        @Override public void run() {
            if (!isEnabled(SpaceKeepAliveService.this)) {
                shutdownNow();
                return;
            }
            if (isSuspended(SpaceKeepAliveService.this)) {
                unbindAllSlots();
                updateNotification(0, true);
            } else {
                reconcileBindings();
            }
            handler.postDelayed(this, POLL_MS);
        }
    };

    private final class SlotBinding implements ServiceConnection {
        final int slot;
        boolean bound = true;

        SlotBinding(int slot) {
            this.slot = slot;
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            Log.i(TAG, "bound slot=:p" + slot);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            Log.i(TAG, "disconnected slot=:p" + slot + ", releasing binding");
            handler.post(() -> releaseSlot(slot, this));
        }

        @Override public void onBindingDied(ComponentName name) {
            Log.i(TAG, "binding died slot=:p" + slot + ", releasing binding");
            handler.post(() -> releaseSlot(slot, this));
        }
    }

    private static Context hostContext(Context fallback) {
        try {
            Context host = (Context) Class.forName("top.niunaijun.blackbox.BlackBoxCore")
                .getMethod("getContext").invoke(null);
            if (host != null) return host;
        } catch (Throwable ignored) { }
        return fallback == null ? null : fallback.getApplicationContext();
    }

    public static boolean isEnabled(Context context) {
        Context host = hostContext(context);
        if (host == null) return true;
        File file = new File(host.getFilesDir(), STATE_FILE);
        if (!file.exists()) return true; // Enabled by default in v462.
        try (FileInputStream in = new AtomicFile(file).openRead()) {
            int value = in.read();
            return value != 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void setEnabled(Context context, boolean enabled) {
        Context host = hostContext(context);
        if (host == null) return;
        File file = new File(host.getFilesDir(), STATE_FILE);
        AtomicFile atomic = new AtomicFile(file);
        try {
            FileOutputStream out = atomic.startWrite();
            try {
                out.write(enabled ? 1 : 0);
                out.flush();
                atomic.finishWrite(out);
            } catch (Throwable error) {
                atomic.failWrite(out);
                throw error;
            }
        } catch (Throwable error) {
            Log.w(TAG, "Failed to persist keep-alive state", error);
        }
        if (enabled) {
            clearSuspend(host);
            sync(host);
        } else {
            stop(host);
        }
    }

    public static void syncIfEnabled(Context context) {
        Context host = hostContext(context);
        if (host == null || !isEnabled(host) || isSuspended(host)) return;
        sync(host);
    }

    public static void sync(Context context) {
        Context host = hostContext(context);
        if (host == null) return;
        try {
            Intent intent = new Intent();
            intent.setClassName(host.getPackageName(), SpaceKeepAliveService.class.getName());
            intent.setAction(ACTION_SYNC);
            if (Build.VERSION.SDK_INT >= 26) host.startForegroundService(intent);
            else host.startService(intent);
        } catch (Throwable error) {
            Log.w(TAG, "Cannot start keep-alive service: " + error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    public static void stop(Context context) {
        Context host = hostContext(context);
        if (host == null) return;
        try {
            Intent intent = new Intent();
            intent.setClassName(host.getPackageName(), SpaceKeepAliveService.class.getName());
            intent.setAction(ACTION_STOP);
            host.startService(intent);
        } catch (Throwable ignored) { }
    }

    /** Temporarily release all slot bindings before stopping/killing game processes. */
    public static void suspend(Context context) {
        Context host = hostContext(context);
        if (host == null) return;
        try {
            File flag = new File(host.getFilesDir(), SUSPEND_FILE);
            try (FileOutputStream out = new FileOutputStream(flag)) {
                out.write('1');
            }
        } catch (Throwable ignored) { }
        try {
            Intent intent = new Intent();
            intent.setClassName(host.getPackageName(), SpaceKeepAliveService.class.getName());
            intent.setAction(ACTION_SUSPEND);
            host.startService(intent);
        } catch (Throwable ignored) { }
        SystemClock.sleep(300);
    }

    public static void clearSuspend(Context context) {
        Context host = hostContext(context);
        if (host == null) return;
        try {
            new File(host.getFilesDir(), SUSPEND_FILE).delete();
        } catch (Throwable ignored) { }
    }

    private static boolean isSuspended(Context context) {
        Context host = hostContext(context);
        return host != null && new File(host.getFilesDir(), SUSPEND_FILE).exists();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_SYNC : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            setEnabledFileOnly(false);
            shutdownNow();
            return START_NOT_STICKY;
        }
        if (ACTION_SUSPEND.equals(action)) {
            unbindAllSlots();
            if (foregroundStarted) updateNotification(0, true);
            return START_NOT_STICKY;
        }
        if (!isEnabled(this)) {
            shutdownNow();
            return START_NOT_STICKY;
        }
        ensureForeground(0, isSuspended(this));
        handler.removeCallbacks(pollTask);
        if (isSuspended(this)) {
            unbindAllSlots();
        } else {
            reconcileBindings();
        }
        handler.postDelayed(pollTask, POLL_MS);
        return START_STICKY;
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(pollTask);
        unbindAllSlots();
        foregroundStarted = false;
        super.onDestroy();
    }

    private void setEnabledFileOnly(boolean enabled) {
        File file = new File(getFilesDir(), STATE_FILE);
        AtomicFile atomic = new AtomicFile(file);
        try {
            FileOutputStream out = atomic.startWrite();
            try {
                out.write(enabled ? 1 : 0);
                out.flush();
                atomic.finishWrite(out);
            } catch (Throwable error) {
                atomic.failWrite(out);
            }
        } catch (Throwable ignored) { }
    }

    private void shutdownNow() {
        handler.removeCallbacks(pollTask);
        unbindAllSlots();
        if (foregroundStarted) {
            try { stopForeground(true); } catch (Throwable ignored) { }
            foregroundStarted = false;
        }
        stopSelf();
    }

    private void ensureForeground(int activeSpaces, boolean suspended) {
        ensureChannel();
        Notification notification = buildNotification(activeSpaces, suspended);
        startForeground(NOTIFICATION_ID, notification);
        foregroundStarted = true;
        lastProtectedCount = suspended ? -2 : activeSpaces;
    }

    private void updateNotification(int activeSpaces, boolean suspended) {
        int key = suspended ? -2 : activeSpaces;
        if (key == lastProtectedCount) return;
        lastProtectedCount = key;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(activeSpaces, suspended));
        } catch (Throwable ignored) { }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID, "多开后台防杀保活", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("保持多开游戏空间在后台不被系统高 CPU 机制误杀");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    private Notification buildNotification(int activeSpaces, boolean suspended) {
        int pendingFlags = Build.VERSION.SDK_INT >= 23
            ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            : PendingIntent.FLAG_UPDATE_CURRENT;
        Intent home = new Intent();
        home.setClassName(getPackageName(), "com.example.myapp.enginediag.DiagnosticActivity");
        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openHome = PendingIntent.getActivity(this, 1, home, pendingFlags);

        Intent stopIntent = new Intent(this, SpaceKeepAliveService.class).setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 2, stopIntent, pendingFlags);

        String text = suspended
            ? "资源同步或维护中，暂缓后台绑定"
            : (activeSpaces > 0
                ? "正在保护 " + activeSpaces + " 个运行中的游戏空间（防后台查杀）"
                : "已开启，进入游戏空间后自动保护后台");

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("多开空间防杀保活运行中")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openHome)
            .addAction(0, "停止保活", stopPending);
        return builder.build();
    }

    private void reconcileBindings() {
        Set<Integer> activeSlots = findActiveGameSlots();
        // Release bindings for any slot no longer running a live game space.
        Iterator<Map.Entry<Integer, SlotBinding>> it = bindings.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, SlotBinding> entry = it.next();
            if (!activeSlots.contains(entry.getKey())) {
                SlotBinding binding = entry.getValue();
                it.remove();
                safeUnbind(binding);
            }
        }
        // Bind only slots that currently host a live game space process.
        for (int slot : activeSlots) {
            if (bindings.containsKey(slot)) continue;
            Class<?> target = SpaceKeepAliveSlot.forSlot(slot);
            if (target == null) continue;
            SlotBinding binding = new SlotBinding(slot);
            try {
                boolean ok = bindService(new Intent(this, target), binding,
                    Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
                if (ok) {
                    bindings.put(slot, binding);
                } else {
                    binding.bound = false;
                }
            } catch (Throwable error) {
                binding.bound = false;
                Log.w(TAG, "bindService failed for slot :p" + slot, error);
            }
        }
        updateNotification(activeSlots.size(), false);
    }

    private void releaseSlot(int slot, SlotBinding expected) {
        SlotBinding current = bindings.get(slot);
        if (current == expected) {
            bindings.remove(slot);
            safeUnbind(expected);
            updateNotification(bindings.size(), false);
        }
    }

    private void unbindAllSlots() {
        if (bindings.isEmpty()) return;
        List<SlotBinding> list = new ArrayList<>(bindings.values());
        bindings.clear();
        for (SlotBinding binding : list) safeUnbind(binding);
        Log.i(TAG, "unbound all keep-alive slots (" + list.size() + ")");
    }

    private void safeUnbind(SlotBinding binding) {
        if (binding == null || !binding.bound) return;
        binding.bound = false;
        try {
            unbindService(binding);
        } catch (Throwable ignored) { }
    }

    /** Inspect BlackBox's in-process BProcessManagerService (:black) for active game slots. */
    private Set<Integer> findActiveGameSlots() {
        Set<Integer> slots = new HashSet<>();
        try {
            Class<?> mgrClass = Class.forName("top.niunaijun.blackbox.core.system.BProcessManagerService");
            Object mgr = mgrClass.getField("sBProcessManagerService").get(null);
            if (mgr == null) return slots;
            Field lockField = mgrClass.getDeclaredField("mProcessLock");
            lockField.setAccessible(true);
            Object lock = lockField.get(mgr);
            Field listField = mgrClass.getDeclaredField("mPidsSelfLocked");
            listField.setAccessible(true);
            List<?> snapshot;
            synchronized (lock) {
                List<?> raw = (List<?>) listField.get(mgr);
                snapshot = raw == null ? java.util.Collections.emptyList() : new ArrayList<>(raw);
            }
            for (Object proc : snapshot) {
                if (proc == null) continue;
                ApplicationInfo info = (ApplicationInfo) proc.getClass().getField("info").get(proc);
                if (info == null || !GameSpaceLauncher.GAME.equals(info.packageName)) continue;
                int userId = proc.getClass().getField("userId").getInt(proc);
                int bpid = proc.getClass().getField("bpid").getInt(proc);
                if (userId < 0 || userId > 4 || bpid < 0 || bpid >= MAX_SLOTS) continue;
                IInterface appThread = (IInterface) proc.getClass().getField("appThread").get(proc);
                if (appThread == null) continue;
                IBinder binder = appThread.asBinder();
                if (binder != null && binder.isBinderAlive() && binder.pingBinder()) {
                    slots.add(bpid);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "findActiveGameSlots failed: " + error.getClass().getSimpleName());
        }
        return slots;
    }
}

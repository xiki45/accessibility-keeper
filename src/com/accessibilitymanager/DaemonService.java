package com.accessibilitymanager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

/**
 * 保活服务。
 *
 * 生命周期要点：
 *   1. 观察者在 onCreate 注册，注册状态用 boolean 跟踪，onDestroy 安全注销；
 *   2. startForeground 放在 onStartCommand，保证 5 秒内完成；若配置已停用则干净退出；
 *   3. 监听 enabled_accessibility_services 与 accessibility_enabled 两个设置项；
 *   4. 巡检放到 KeepAlive 后台执行器，不阻塞主线程；状态变化实时刷新通知栏；
 *   5. 配置全部来自 device-protected storage，direct boot 阶段读也不抛。
 */
public class DaemonService extends Service {

    private static final String CHANNEL_ID = "keepalive";
    private static final int NOTIF_ID = 1001;
    private static final long TICK_MS = 30_000L;
    /** 设置变化的去抖窗口：自己的写入也会回调进来，短时间合并成一次巡检 */
    private static final long OBSERVE_DEBOUNCE_MS = 800L;

    /** 给界面用的真实运行状态（同进程静态标记，比读配置猜"是否在跑"可靠） */
    private static volatile boolean running;

    private Prefs prefs;
    private ContentObserver observer;
    private boolean observerRegistered = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable tick;
    private final Runnable observeTick = new Runnable() {
        @Override
        public void run() {
            runKeepAlive();
        }
    };
    private final KeepAlive.StatusListener statusListener = new KeepAlive.StatusListener() {
        @Override
        public void onStatusChanged() {
            if (running) {
                updateNotification();
            }
        }
    };

    static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        prefs = new Prefs(this);
        createChannel();
        registerObserver();
        KeepAlive.setStatusListener(statusListener);
        tick = new Runnable() {
            @Override
            public void run() {
                runKeepAlive();
                handler.postDelayed(this, TICK_MS);
            }
        };
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean foreground = true;
        try {
            startForeground(NOTIF_ID, buildNotification());
        } catch (Throwable t) {
            foreground = false;
        }
        if (!foreground) {
            // 前台通知起不来（通知权限被拒 / FGS 限制）：降级为 JobScheduler 兜底，干净退出。
            Scheduler.schedule(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        // 已停用保活（例如 START_STICKY 异常重建）：做完自愈后干净退出，不再常驻写设置
        boolean enabled = false;
        try {
            enabled = prefs != null && prefs.enabled();
        } catch (Throwable ignored) {
        }
        if (!enabled) {
            KeepAlive.checkAsync(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!observerRegistered) {
            registerObserver();
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        KeepAlive.setStatusListener(null);
        if (tick != null) {
            handler.removeCallbacks(tick);
            tick = null;
        }
        handler.removeCallbacks(observeTick);
        if (observerRegistered) {
            try {
                getContentResolver().unregisterContentObserver(observer);
            } catch (Throwable ignored) {
            }
            observerRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- 保活

    private void registerObserver() {
        try {
            if (observer == null) {
                observer = new ContentObserver(handler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        handler.removeCallbacks(observeTick);
                        handler.postDelayed(observeTick, OBSERVE_DEBOUNCE_MS);
                    }
                };
            }
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(A11y.KEY), false, observer);
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(Health.KEY_MASTER), false, observer);
            observerRegistered = true;
        } catch (Throwable ignored) {
            observerRegistered = false;
        }
    }

    /** 触发一次后台巡检（通知栏由 statusListener 实时刷新） */
    private void runKeepAlive() {
        if (prefs == null) {
            return;
        }
        boolean allowToast = false;
        try {
            allowToast = prefs.toast();
        } catch (Throwable ignored) {
        }
        KeepAlive.checkAsync(this, allowToast);
    }

    // ---------------------------------------------------------------- 通知

    private void createChannel() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "无障碍保活", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.enableLights(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = "无障碍保活运行中";
        String text;
        if (!A11y.canWrite(this)) {
            text = "缺少写设置权限，点此查看授权方法";
        } else {
            text = KeepAlive.summary();
            String detail = KeepAlive.detail();
            if (detail != null && detail.length() > 0) {
                text = text + " · " + detail;
            }
        }

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false);
        // 通知图标染色跟随当前莫奈主色（取色失败就保持系统默认）
        try {
            b.setColor(Monet.quickScheme(this, Monet.isDark(this)).primary);
        } catch (Throwable ignored) {
        }
        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification());
            }
        } catch (Throwable ignored) {
        }
    }
}

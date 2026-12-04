package com.accessibilitymanager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;

/**
 * 开机启动。
 *
 * 未解锁就直接返回，等 USER_UNLOCKED 再来一次；配置本身存在
 * device-protected storage，解锁后读取永远安全。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (action == null) {
            return;
        }
        // direct-boot 阶段：不碰任何业务逻辑
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            return;
        }
        try {
            UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
            if (um != null && !um.isUserUnlocked()) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        // 即使未开启"开机自启"或已停用保活，若上次重绑摘除中途重启，仍必须先自愈补回
        try {
            KeepAlive.selfHeal(context);
        } catch (Throwable ignored) {
        }
        Prefs prefs = new Prefs(context);
        if (!prefs.boot() || !prefs.enabled() || prefs.daemon().isEmpty()) {
            return;
        }
        // 系统级兜底：即使下面的服务启动被拦截，JobScheduler 仍会周期巡检
        Scheduler.schedule(context);
        // 先尝试 startService，若被后台限制再尝试 startForegroundService；
        // DaemonService.onStartCommand 内若 startForeground 失败会自动降级退出，不留异常服务。
        Intent svc = new Intent(context, DaemonService.class);
        try {
            context.startService(svc);
        } catch (Throwable t) {
            try {
                context.startForegroundService(svc);
            } catch (Throwable ignored) {
            }
        }
    }
}

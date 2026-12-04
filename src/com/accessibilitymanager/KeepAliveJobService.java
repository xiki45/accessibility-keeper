package com.accessibilitymanager;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * 兜底巡检。
 *
 * HyperOS / MIUI 会拦截"后台启动服务"（BOOT_COMPLETED 场景实测被拒），
 * 但 JobScheduler 由系统调度，不受该限制。每 15 分钟检查一次，
 * 即使前台服务被杀、开机服务没起来，也能把被关掉的无障碍服务补回来。
 *
 * onStartJob 返回 true，并在后台巡检及其异步写回/重绑完成后再调用 jobFinished，
 * 防止提前释放 WakeLock 导致 700ms 后的重绑写回被进程冻结卡住。
 */
public class KeepAliveJobService extends JobService {

    private volatile boolean stopped;

    @Override
    public boolean onStartJob(final JobParameters params) {
        stopped = false;
        KeepAlive.checkForJob(this, new Runnable() {
            @Override
            public void run() {
                if (!stopped) {
                    try {
                        jobFinished(params, false);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        stopped = true;
        return true;
    }
}

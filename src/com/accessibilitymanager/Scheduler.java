package com.accessibilitymanager;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;

/** JobScheduler 注册 / 取消 */
final class Scheduler {

    static final int JOB_ID = 1001;
    private static final long PERIOD_MS = 15 * 60 * 1000L;

    private Scheduler() {
    }

    static void schedule(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js == null) {
                return;
            }
            // 每次 onResume 都重排同一个 JOB_ID 会把周期任务无限推迟
            // （schedule 对已存在的 id 是"替换"，周期从现在重新计时）
            if (js.getPendingJob(JOB_ID) != null) {
                return;
            }
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(ctx, KeepAliveJobService.class))
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                    .build();
            js.schedule(job);
        } catch (Throwable ignored) {
        }
    }

    static void cancel(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js != null) {
                js.cancel(JOB_ID);
            }
        } catch (Throwable ignored) {
        }
    }
}

package com.accessibilitymanager;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 保活状态机（进程内单例，前台服务、JobService 与界面共用）。
 *
 * 设计要点：
 *   1. 按目标 key 隔离退避、冷却与掉线轮次，单个异常目标不连坐其他健康服务；
 *   2. 所有 IPC / 设置读写统一在后台单线程执行器运行，不阻塞主线程；
 *   3. 先同步落盘 pendingRebind 再摘除；若摘空导致无障碍总开关归零，写回时联动恢复总开关；
 *   4. 校验与重绑的异步回调可追踪、防重入，且在停止保活时不会发出幽灵写入或提示；
 *   5. 状态变更实时回调通知栏，不再滞后 30 秒。
 */
final class KeepAlive {

    interface StatusListener {
        void onStatusChanged();
    }

    // 状态签名：只有签名变化才提示
    static final String SIG_OK = "ok";
    static final String SIG_EMPTY = "empty";
    static final String SIG_NO_PERM = "noperm";
    static final String SIG_WRITING = "writing";
    static final String SIG_RECOVER = "recover";
    static final String SIG_REVERT = "revert";
    static final String SIG_BLOCKED = "blocked";
    static final String SIG_A11Y_OFF = "a11yoff";
    static final String SIG_NOT_RUNNING = "notrunning";
    static final String SIG_UNAVAILABLE = "unavailable";
    static final String SIG_DROP = "drop";
    static final String SIG_FAIL = "fail";
    static final String SIG_REBIND = "rebind";

    private static final long REBIND_OFF_MS = 700L;
    private static final long REBIND_VERIFY_MS = 5_000L;
    private static final long REBIND_COOLDOWN_MS = 2 * 60 * 1000L;
    private static final int REBIND_LIMIT = 3;
    private static final long REBIND_BACKOFF_MS = 10 * 60 * 1000L;

    private static final long VERIFY_DELAY_MS = 2500L;
    private static final int REVERT_LIMIT = 3;
    private static final long BACKOFF_MS = 5 * 60 * 1000L;
    private static final long STABLE_MS = 10 * 60 * 1000L;
    private static final long TOAST_GAP_MS = 15 * 1000L;
    private static final int NOT_RUNNING_ROUNDS = 2;
    /** [A3] 两次 NOT_RUNNING 采样之间至少间隔 20s */
    private static final long NOT_RUNNING_SAMPLE_GAP_MS = 20_000L;
    /** Job 等待异步动作完成的最大兜底时长 */
    private static final long JOB_ASYNC_GUARD_MS = 8_000L;

    /** 单目标独立状态：避免单个坏目标拖死其他健康目标 */
    private static final class TargetState {
        int revertCount;
        long lastWriteAt;
        long backoffUntil;

        int notRunningRounds;
        long lastNotRunningAt;

        long lastRebindAt;
        int rebindFailures;
        long rebindBackoffUntil;
    }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Map<String, TargetState> TARGETS = new HashMap<String, TargetState>();

    private static Handler handler;
    private static volatile StatusListener statusListener;

    private static long lastToastAt;
    private static String lastSig = "";
    private static String lastToastSig = "";
    private static volatile String summary = "尚未开始";
    private static volatile String detail = "";

    // 写回校验运行时状态
    private static boolean verifyPending;
    private static final Set<String> verifyKeys = new HashSet<String>();
    private static Runnable verifyRunnable;

    // 主动重绑运行时状态（覆盖摘除 → 写回 → 回读校验完整窗口，避免 ContentObserver 撞车）
    private static boolean rebinding;
    private static long rebindingUntil;
    private static final Set<String> lastRebindKeys = new HashSet<String>();
    private static Runnable finishRebindRunnable;
    private static Runnable verifyRebindRunnable;

    // 供 JobService 等待异步步骤完成后再释放 WakeLock
    private static final List<Runnable> jobCompletionCallbacks = new ArrayList<Runnable>();

    private KeepAlive() {
    }

    static void setStatusListener(StatusListener listener) {
        statusListener = listener;
    }

    /** 通知栏用的一行状态 */
    static String summary() {
        return summary;
    }

    /** 具体问题描述（正常时为空） */
    static String detail() {
        return detail;
    }

    /** 是否存在处于拦截退避期的目标 */
    static synchronized boolean inBackoff() {
        long now = SystemClock.elapsedRealtime();
        for (TargetState st : TARGETS.values()) {
            if (now < st.backoffUntil || now < st.rebindBackoffUntil) {
                return true;
            }
        }
        return false;
    }

    /**
     * 用户手动重新开始保活或修改目标列表时调用：清空所有退避/冷却/失败计数，
     * 避免用户修好系统设置后仍被旧的 5~10 分钟退避期卡住。
     */
    static synchronized void resetBackoff() {
        for (TargetState st : TARGETS.values()) {
            st.revertCount = 0;
            st.backoffUntil = 0;
            st.rebindFailures = 0;
            st.rebindBackoffUntil = 0;
            st.lastRebindAt = 0;
            st.notRunningRounds = 0;
            st.lastNotRunningAt = 0;
        }
        lastToastSig = "";
    }

    /**
     * 停止保活时取消非补偿类的待执行回调（verify / verifyRebind），
     * 但保留 finishRebind 以确保已摘除的目标仍能被安全写回。
     */
    static synchronized void cancelPendingNonHeal() {
        Handler h = main();
        if (verifyRunnable != null) {
            h.removeCallbacks(verifyRunnable);
            verifyRunnable = null;
        }
        verifyPending = false;
        verifyKeys.clear();

        if (verifyRebindRunnable != null) {
            h.removeCallbacks(verifyRebindRunnable);
            verifyRebindRunnable = null;
            rebinding = false;
            rebindingUntil = 0;
            lastRebindKeys.clear();
        }
        flushJobCallbacks();
    }

    /** 异步触发一次巡检（DaemonService 使用，避免阻塞主线程） */
    static void checkAsync(Context ctx, final boolean allowToast) {
        if (ctx == null) {
            return;
        }
        final Context app = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                check(app, allowToast);
            }
        });
    }

    /**
     * JobService 专用巡检入口：
     * 在后台线程执行 selfHeal + check，若本次触发了异步写回校验或重绑，
     * 会等到异步结束（或最长 {@link #JOB_ASYNC_GUARD_MS} 兜底）再回调 {@code onDone}，
     * 防止 onStartJob 提前返回 false 导致系统冻结进程、700ms 后的写回无法执行。
     */
    static void checkForJob(Context ctx, final Runnable onDone) {
        if (ctx == null) {
            if (onDone != null) {
                onDone.run();
            }
            return;
        }
        final Context app = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                boolean hasAsync = false;
                try {
                    selfHeal(app);
                    if (new Prefs(app).enabled()) {
                        hasAsync = checkInternal(app, false);
                    }
                } catch (Throwable ignored) {
                }
                if (onDone == null) {
                    return;
                }
                if (!hasAsync) {
                    onDone.run();
                    return;
                }
                synchronized (KeepAlive.class) {
                    if (!rebinding && !verifyPending) {
                        onDone.run();
                        return;
                    }
                    final boolean[] done = new boolean[]{false};
                    final Runnable once = new Runnable() {
                        @Override
                        public void run() {
                            synchronized (KeepAlive.class) {
                                if (done[0]) {
                                    return;
                                }
                                done[0] = true;
                            }
                            onDone.run();
                        }
                    };
                    jobCompletionCallbacks.add(once);
                    main().postDelayed(once, JOB_ASYNC_GUARD_MS);
                }
            }
        });
    }

    /** 同步诊断 + 按需写回（请在后台线程调用） */
    static synchronized void check(Context ctx, boolean allowToast) {
        checkInternal(ctx, allowToast);
    }

    /** 静默修复入口 */
    static void checkSilently(Context ctx) {
        check(ctx, false);
    }

    /** @return true 表示本次调度了需要等待完成的异步操作（重绑或写回校验） */
    private static synchronized boolean checkInternal(Context ctx, boolean allowToast) {
        if (ctx == null) {
            return false;
        }
        final Context app = ctx.getApplicationContext() == null
                ? ctx : ctx.getApplicationContext();
        long now = SystemClock.elapsedRealtime();

        Prefs prefs;
        try {
            prefs = new Prefs(app);
        } catch (Throwable t) {
            return false;
        }

        // 重绑窗口覆盖摘除 → 700ms 写回 → 5s 回读校验；
        // 超时说明定时器被冻结或丢失，立刻解除标志并走 selfHeal 自愈。
        if (rebinding) {
            if (now < rebindingUntil) {
                return true;
            }
            rebinding = false;
            rebindingUntil = 0;
            lastRebindKeys.clear();
        }
        selfHeal(app, prefs);

        // 保活已停用：完成自愈后直接结束，不再写设置或弹提示
        if (!prefs.enabled()) {
            return false;
        }

        String wanted;
        try {
            wanted = prefs.daemon();
        } catch (Throwable t) {
            return false;
        }
        if (wanted.isEmpty()) {
            TARGETS.clear();
            post(app, allowToast, SIG_EMPTY, "尚未选择要保活的无障碍服务", "");
            return false;
        }
        if (!A11y.canWrite(app)) {
            post(app, allowToast, SIG_NO_PERM, "缺少写设置权限", "激活写设置权限后才能自动恢复");
            return false;
        }

        Health.Report rep = Health.inspect(app, wanted);
        pruneTargets(rep);

        // ---- 1. 已卸载的目标：确定性剔除，只提示一次 ----
        String deadMsg = "";
        if (rep.uninstalled > 0) {
            deadMsg = drop(app, prefs, rep);
            wanted = prefs.daemon();
            if (wanted.isEmpty()) {
                TARGETS.clear();
                post(app, allowToast, SIG_DROP, "保活列表已清空", deadMsg);
                return false;
            }
            rep = Health.inspect(app, wanted);
            pruneTargets(rep);
        }

        String unavailable = unavailableNote(rep);

        // ---- 2. 需要写回（按目标隔离退避与校验中状态） ----
        // 注意：当设备上最后一个无障碍服务被关闭时，AOSP AMS 会自动把 accessibility_enabled 置 0；
        // 因此 NEED_WRITE 必须在 !rep.a11yOn 之前处理，否则单服务或全部服务被关后会死锁。
        if (rep.needWrite > 0) {
            List<Health.Entry> toWrite = new ArrayList<Health.Entry>();
            List<Health.Entry> backedOff = new ArrayList<Health.Entry>();
            long minRemainSec = Long.MAX_VALUE;
            boolean allAlreadyVerifying = true;

            for (Health.Entry e : rep.entries) {
                if (e.state != Health.NEED_WRITE) {
                    continue;
                }
                TargetState st = stateOf(e.key);
                if (now < st.backoffUntil) {
                    backedOff.add(e);
                    long sec = Math.max(1L, (st.backoffUntil - now) / 1000L);
                    if (sec < minRemainSec) {
                        minRemainSec = sec;
                    }
                    continue;
                }
                if (!verifyPending || !verifyKeys.contains(e.key)) {
                    allAlreadyVerifying = false;
                }
                toWrite.add(e);
            }

            if (!toWrite.isEmpty()) {
                if (verifyPending && allAlreadyVerifying) {
                    // 刚写回正在等待 2.5s 校验，不重复写入也不重复累加撤回计数
                    return true;
                }
                StringBuilder writeIds = new StringBuilder();
                Set<String> writtenKeys = new HashSet<String>();
                for (Health.Entry e : toWrite) {
                    TargetState st = stateOf(e.key);
                    st.notRunningRounds = 0;
                    st.lastNotRunningAt = 0;
                    writtenKeys.add(e.key);
                    if (writeIds.length() > 0) {
                        writeIds.append(':');
                    }
                    writeIds.append(e.id);
                }
                if (A11y.writeMerged(app, writeIds.toString(), rep.deadKeys())) {
                    if (!Health.masterOn(app)) {
                        A11y.ensureMasterOn(app);
                    }
                    for (String k : writtenKeys) {
                        stateOf(k).lastWriteAt = now;
                    }
                    postQuiet(SIG_WRITING, "正在恢复…",
                            combine(deadMsg, joinLabels(toWrite) + " 已写回，正在校验"));
                    scheduleVerify(app, allowToast, writtenKeys);
                    return true;
                } else {
                    post(app, allowToast, SIG_FAIL, "写入系统设置失败", "请重新激活写设置权限");
                    return false;
                }
            }

            // 所有待写目标都在退避期
            if (!backedOff.isEmpty() && rep.notRunning == 0) {
                postQuiet(SIG_BLOCKED, "保活暂停中",
                        joinLabels(backedOff) + " 反复被系统关闭，" + minRemainSec + " 秒后重试");
                return false;
            }
        }

        // ---- 3. 无障碍总开关（服务已在设置里但总开关仍关闭时才提示） ----
        if (!rep.a11yOn) {
            post(app, allowToast, SIG_A11Y_OFF, "无障碍总开关已关闭",
                    "目标服务无法运行，请在系统设置里打开无障碍");
            return false;
        }

        // 清理已恢复目标的掉线轮次与长期稳定后的撤回计数
        for (Health.Entry e : rep.entries) {
            TargetState st = stateOf(e.key);
            if (e.state != Health.NOT_RUNNING) {
                st.notRunningRounds = 0;
                st.lastNotRunningAt = 0;
            }
            if (e.state == Health.OK && st.lastWriteAt > 0 && now - st.lastWriteAt > STABLE_MS) {
                st.revertCount = 0;
            }
        }

        // ---- 4. 有设置但没跑起来（按目标独立计数、冷却与退避） ----
        if (rep.notRunning > 0) {
            List<Health.Entry> readyToRebind = new ArrayList<Health.Entry>();
            List<Health.Entry> warmingUp = new ArrayList<Health.Entry>();
            List<Health.Entry> inRebindBackoff = new ArrayList<Health.Entry>();
            List<Health.Entry> inCooldown = new ArrayList<Health.Entry>();
            long minBackoffSec = Long.MAX_VALUE;

            for (Health.Entry e : rep.entries) {
                if (e.state != Health.NOT_RUNNING) {
                    continue;
                }
                TargetState st = stateOf(e.key);
                boolean spaced = st.lastNotRunningAt == 0
                        || now - st.lastNotRunningAt >= NOT_RUNNING_SAMPLE_GAP_MS;
                if (spaced) {
                    st.lastNotRunningAt = now;
                    st.notRunningRounds++;
                }
                if (st.notRunningRounds < NOT_RUNNING_ROUNDS) {
                    warmingUp.add(e);
                    continue;
                }
                if (now < st.rebindBackoffUntil) {
                    inRebindBackoff.add(e);
                    long sec = Math.max(1L, (st.rebindBackoffUntil - now) / 1000L);
                    if (sec < minBackoffSec) {
                        minBackoffSec = sec;
                    }
                    continue;
                }
                if (st.lastRebindAt == 0 || now - st.lastRebindAt >= REBIND_COOLDOWN_MS) {
                    readyToRebind.add(e);
                } else {
                    inCooldown.add(e);
                }
            }

            if (!readyToRebind.isEmpty()) {
                return startRebind(app, readyToRebind, allowToast);
            }
            if (!warmingUp.isEmpty()) {
                postQuiet(SIG_WRITING, "正在校验…", joinLabels(warmingUp) + " 启动中");
                return false;
            }
            if (!inRebindBackoff.isEmpty()) {
                post(app, allowToast, SIG_BLOCKED, "自动重新拉起暂停",
                        joinLabels(inRebindBackoff) + " 连续重绑后仍未运行，"
                                + minBackoffSec + " 秒后重试；"
                                + "可先打开一次该应用并检查省电/自启动");
                return false;
            }
            if (!inCooldown.isEmpty()) {
                post(app, allowToast, SIG_NOT_RUNNING, joinLabels(inCooldown) + " 未运行",
                        combine("系统里的绑定已失效（进程被杀后 framework 会记为 crashed，"
                                        + "不会自行重 Bind）：稍后会自动重试；"
                                        + "打开一次该应用可清掉系统的 stopped 标记",
                                unavailable));
                return false;
            }
        }

        // ---- 5. 正常 ----
        if (verifyPending) {
            postQuiet(SIG_WRITING, "正在校验…", "");
            return true;
        }
        if (unavailable.length() > 0) {
            post(app, allowToast, SIG_UNAVAILABLE,
                    "正在保活 " + rep.aliveCount + " 个服务", unavailable);
            return false;
        }
        post(app, allowToast, SIG_OK,
                "正在保活 " + rep.aliveCount + " 个无障碍服务",
                deadMsg);
        return false;
    }

    // ---------------------------------------------------------------- 内部

    private static TargetState stateOf(String key) {
        TargetState st = TARGETS.get(key);
        if (st == null) {
            st = new TargetState();
            TARGETS.put(key, st);
        }
        return st;
    }

    private static void pruneTargets(Health.Report rep) {
        Set<String> active = new HashSet<String>();
        for (Health.Entry e : rep.entries) {
            active.add(e.key);
        }
        Iterator<String> it = TARGETS.keySet().iterator();
        while (it.hasNext()) {
            if (!active.contains(it.next())) {
                it.remove();
            }
        }
    }

    private static String joinLabels(List<Health.Entry> entries) {
        StringBuilder sb = new StringBuilder();
        for (Health.Entry e : entries) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(e.label == null || e.label.isEmpty() ? e.pkg : e.label);
        }
        return sb.length() == 0 ? "目标服务" : sb.toString();
    }

    /** 把已卸载的目标从保活列表和系统设置里剔除，返回给用户看的说明 */
    private static String drop(Context ctx, Prefs prefs, Health.Report rep) {
        String alive = rep.keptWanted();
        String before = prefs.daemon();
        if (alive.equals(before)) {
            return "";
        }
        String deadLabels = rep.labels(Health.GONE_UNINSTALLED);
        try {
            prefs.setDaemon(alive);
        } catch (Throwable ignored) {
        }
        try {
            A11y.writeMerged(ctx, alive, rep.deadKeys());
        } catch (Throwable ignored) {
        }
        return deadLabels + " 的应用已卸载，已从保活列表移除";
    }

    /** "暂时不可用 / 系统抑制 / 服务已不存在"的说明，没有则返回空串 */
    private static String unavailableNote(Health.Report rep) {
        String note = "";
        if (rep.suspended > 0) {
            note = rep.labels(Health.SUSPENDED)
                    + " 处于停用状态（打开一次该应用即可恢复）";
        }
        if (rep.suppressed > 0) {
            note = combine(note, rep.labels(Health.SUPPRESSED)
                    + " 同时掉线，疑似系统级抑制，暂不重绑");
        }
        if (rep.goneComponent > 0) {
            note = combine(note, rep.labels(Health.GONE_COMPONENT)
                    + " 的无障碍服务已不存在，可在界面里清理");
        }
        return note;
    }

    private static String combine(String a, String b) {
        if (a == null || a.length() == 0) {
            return b == null ? "" : b;
        }
        if (b == null || b.length() == 0) {
            return a;
        }
        return a + "；" + b;
    }

    /**
     * 主动重绑：把 NOT_RUNNING 的目标从设置串里摘掉，等系统处理完这次"组件消失"
     * 再写回。摘掉负责清掉 framework 的 crashed 标记。
     */
    private static boolean startRebind(Context app, List<Health.Entry> targets, boolean allowToast) {
        Set<String> keys = new HashSet<String>();
        StringBuilder ids = new StringBuilder();
        for (Health.Entry e : targets) {
            keys.add(e.key);
            if (ids.length() > 0) {
                ids.append(':');
            }
            ids.append(e.id);
        }
        if (keys.isEmpty()) {
            return false;
        }

        Prefs prefs;
        String prevPending;
        try {
            prefs = new Prefs(app);
            prevPending = prefs.pendingRebind();
        } catch (Throwable t) {
            return false;
        }
        String mergedPending = prevPending.isEmpty() ? ids.toString() : prevPending + ":" + ids;

        // 先同步落盘补偿记录，再执行摘除。[A4] commit() 失败时取消重绑。
        try {
            if (!prefs.setPendingRebind(mergedPending)) {
                post(app, allowToast, SIG_FAIL, "重绑已取消",
                        "补偿记录落盘失败，未改动系统设置");
                return false;
            }
        } catch (Throwable t) {
            return false;
        }

        // [A9] 只有"当前启用的项全部就是本次要摘的目标"时，才允许把整串写空
        String current = A11y.currentOrFail(app);
        boolean blanksAll = current != null && !current.isEmpty()
                && A11y.mergeExcept(current, "", keys).isEmpty();
        final String labels = joinLabels(targets);
        if (blanksAll) {
            postQuiet(SIG_REBIND, "正在重置绑定 " + labels,
                    "目标为当前唯一启用的服务，本次摘除会短暂关闭全部无障碍服务（700ms 后写回）");
        }
        if (!A11y.writeMerged(app, "", keys, blanksAll)) {
            // 摘除没成功：精确回滚到本次之前的 pending，不误删旧补偿记录
            try {
                if (prevPending.isEmpty()) {
                    prefs.clearPendingRebind();
                } else {
                    prefs.setPendingRebind(prevPending);
                }
            } catch (Throwable ignored) {
            }
            post(app, allowToast, SIG_FAIL, "写入系统设置失败", "请重新激活写设置权限");
            return false;
        }

        long now = SystemClock.elapsedRealtime();
        lastRebindKeys.clear();
        lastRebindKeys.addAll(keys);
        for (String id : A11y.split(mergedPending)) {
            lastRebindKeys.add(Health.canon(id));
        }
        for (String k : keys) {
            TargetState st = stateOf(k);
            st.lastRebindAt = now;
            st.notRunningRounds = 0;
            st.lastNotRunningAt = 0;
        }

        rebinding = true;
        // 整个窗口覆盖摘除(700ms) + 回读(5000ms) + 2s 余量，防止 ContentObserver 撞车
        rebindingUntil = now + REBIND_OFF_MS + REBIND_VERIFY_MS + 2000L;

        final Context ctx = app;
        final boolean toast = allowToast;
        postQuiet(SIG_REBIND, "正在重新拉起 " + labels, "已重置系统里的无障碍绑定，稍后回读校验");

        if (finishRebindRunnable != null) {
            main().removeCallbacks(finishRebindRunnable);
        }
        finishRebindRunnable = new Runnable() {
            @Override
            public void run() {
                WORKER.execute(new Runnable() {
                    @Override
                    public void run() {
                        finishRebind(ctx, toast, labels);
                    }
                });
            }
        };
        main().postDelayed(finishRebindRunnable, REBIND_OFF_MS);
        return true;
    }

    /** 重绑第二步：把本次摘掉的目标写回（并确保总开关恢复），随后回读确认。 */
    private static synchronized void finishRebind(Context app, boolean allowToast, String labels) {
        finishRebindRunnable = null;
        Prefs prefs;
        String pending;
        try {
            prefs = new Prefs(app);
            pending = prefs.pendingRebind();
        } catch (Throwable t) {
            prefs = null;
            pending = "";
        }
        if (pending.isEmpty()) {
            // 已被 selfHeal 提前补回：直接清理运行态，绝不误覆盖为 SIG_EMPTY
            rebinding = false;
            rebindingUntil = 0;
            lastRebindKeys.clear();
            flushJobCallbacks();
            return;
        }
        if (!A11y.writeMerged(app, pending)) {
            rebinding = false;
            rebindingUntil = 0;
            lastRebindKeys.clear();
            post(app, allowToast, SIG_FAIL, "写入系统设置失败", "重新拉起失败，请重新激活写设置权限");
            flushJobCallbacks();
            return;
        }
        // 摘空唯一服务时系统可能自动把 accessibility_enabled 置 0，这里联动恢复
        if (!Health.masterOn(app)) {
            A11y.ensureMasterOn(app);
        }
        if (prefs != null) {
            prefs.clearPendingRebind();
        }

        // 若用户在 700ms 期间停止了保活：完成补偿写回即止，不再进入校验/弹提示
        if (prefs != null && !prefs.enabled()) {
            rebinding = false;
            rebindingUntil = 0;
            lastRebindKeys.clear();
            flushJobCallbacks();
            return;
        }

        postQuiet(SIG_REBIND, "正在校验 " + labels, "");
        final Context ctx = app;
        final boolean toast = allowToast;
        final String targets = labels;
        if (verifyRebindRunnable != null) {
            main().removeCallbacks(verifyRebindRunnable);
        }
        verifyRebindRunnable = new Runnable() {
            @Override
            public void run() {
                WORKER.execute(new Runnable() {
                    @Override
                    public void run() {
                        verifyRebind(ctx, toast, targets);
                    }
                });
            }
        };
        main().postDelayed(verifyRebindRunnable, REBIND_VERIFY_MS);
    }

    /** 重绑结果回读：按目标逐一判定成败，连续失败进入各自静默期。 */
    private static synchronized void verifyRebind(Context app, boolean allowToast, String labels) {
        verifyRebindRunnable = null;
        rebinding = false;
        rebindingUntil = 0;
        Set<String> checkedKeys = new HashSet<String>(lastRebindKeys);
        lastRebindKeys.clear();
        try {
            Prefs prefs;
            String wanted;
            try {
                prefs = new Prefs(app);
                if (!prefs.enabled()) {
                    return;
                }
                wanted = prefs.daemon();
            } catch (Throwable t) {
                return;
            }
            if (wanted.isEmpty() || checkedKeys.isEmpty()) {
                return;
            }
            Health.Report rep = Health.inspect(app, wanted);
            List<Health.Entry> okEntries = new ArrayList<Health.Entry>();
            List<Health.Entry> failEntries = new ArrayList<Health.Entry>();
            List<Health.Entry> newlyBlocked = new ArrayList<Health.Entry>();
            int maxFailures = 0;
            long now = SystemClock.elapsedRealtime();

            for (Health.Entry e : rep.entries) {
                if (!checkedKeys.contains(e.key)) {
                    continue;
                }
                TargetState st = stateOf(e.key);
                if (e.state == Health.OK) {
                    st.rebindFailures = 0;
                    st.rebindBackoffUntil = 0;
                    okEntries.add(e);
                } else {
                    st.rebindFailures++;
                    if (st.rebindFailures >= REBIND_LIMIT) {
                        st.rebindFailures = 0;
                        st.rebindBackoffUntil = now + REBIND_BACKOFF_MS;
                        newlyBlocked.add(e);
                    } else {
                        if (st.rebindFailures > maxFailures) {
                            maxFailures = st.rebindFailures;
                        }
                        failEntries.add(e);
                    }
                }
            }

            if (okEntries.isEmpty() && failEntries.isEmpty() && newlyBlocked.isEmpty()) {
                return;
            }
            if (failEntries.isEmpty() && newlyBlocked.isEmpty()) {
                post(app, allowToast, SIG_RECOVER, "已重新拉起：" + joinLabels(okEntries),
                        unavailableNote(rep));
                return;
            }
            if (!newlyBlocked.isEmpty()) {
                post(app, allowToast, SIG_BLOCKED, "自动重新拉起失败",
                        joinLabels(newlyBlocked) + " 仍未运行；先打开一次该应用（清 stopped 标记）并检查省电/自启动，"
                                + (REBIND_BACKOFF_MS / 60000) + " 分钟后再自动重试");
            } else {
                post(app, allowToast, SIG_NOT_RUNNING, joinLabels(failEntries) + " 仍未运行",
                        "已重置绑定并重写（" + maxFailures + "/" + REBIND_LIMIT
                                + "）；打开一次该应用可让系统重新 Bind");
            }
        } finally {
            flushJobCallbacks();
        }
    }

    private static void scheduleVerify(final Context app, final boolean allowToast, Set<String> keys) {
        verifyPending = true;
        verifyKeys.clear();
        verifyKeys.addAll(keys);
        if (verifyRunnable != null) {
            main().removeCallbacks(verifyRunnable);
        }
        verifyRunnable = new Runnable() {
            @Override
            public void run() {
                WORKER.execute(new Runnable() {
                    @Override
                    public void run() {
                        verify(app, allowToast);
                    }
                });
            }
        };
        main().postDelayed(verifyRunnable, VERIFY_DELAY_MS);
    }

    /** 写完 2.5 秒回读：设置还在不在？不在就是被系统撤回了。 */
    private static synchronized void verify(Context app, boolean allowToast) {
        verifyRunnable = null;
        verifyPending = false;
        Set<String> checkedKeys = new HashSet<String>(verifyKeys);
        verifyKeys.clear();
        try {
            Prefs prefs;
            String wanted;
            try {
                prefs = new Prefs(app);
                if (!prefs.enabled()) {
                    return;
                }
                wanted = prefs.daemon();
            } catch (Throwable t) {
                return;
            }
            if (wanted.isEmpty()) {
                return;
            }
            Health.Report rep = Health.inspect(app, wanted);
            long now = SystemClock.elapsedRealtime();

            List<Health.Entry> reverted = new ArrayList<Health.Entry>();
            List<Health.Entry> newlyBlocked = new ArrayList<Health.Entry>();
            List<Health.Entry> notRunning = new ArrayList<Health.Entry>();
            List<Health.Entry> recovered = new ArrayList<Health.Entry>();
            int maxRevert = 0;

            for (Health.Entry e : rep.entries) {
                if (!checkedKeys.isEmpty() && !checkedKeys.contains(e.key)) {
                    continue;
                }
                TargetState st = stateOf(e.key);
                if (e.state == Health.NEED_WRITE) {
                    st.revertCount++;
                    if (st.revertCount >= REVERT_LIMIT) {
                        st.revertCount = 0;
                        st.backoffUntil = now + BACKOFF_MS;
                        newlyBlocked.add(e);
                    } else {
                        if (st.revertCount > maxRevert) {
                            maxRevert = st.revertCount;
                        }
                        reverted.add(e);
                    }
                } else {
                    st.revertCount = 0;
                    if (e.state == Health.NOT_RUNNING) {
                        notRunning.add(e);
                    } else if (e.state == Health.OK) {
                        recovered.add(e);
                    }
                }
            }

            if (!newlyBlocked.isEmpty()) {
                post(app, allowToast, SIG_BLOCKED,
                        "保活已暂停 5 分钟",
                        joinLabels(newlyBlocked) + " 写入后立刻被系统撤回，"
                                + "多为自启动/省电限制拦截，请手动开启后重试");
                return;
            }
            if (!reverted.isEmpty()) {
                post(app, allowToast, SIG_REVERT,
                        "正在重试（" + maxRevert + "/" + REVERT_LIMIT + "）",
                        joinLabels(reverted) + " 被系统撤回");
                return;
            }
            if (!notRunning.isEmpty()) {
                post(app, allowToast, SIG_NOT_RUNNING,
                        joinLabels(notRunning) + " 仍未运行",
                        "设置已写回但系统没有重新 Bind；稍后会自动重绑，也可打开一次该应用");
                return;
            }
            if (!recovered.isEmpty()) {
                post(app, allowToast, SIG_RECOVER,
                        "已恢复：" + joinLabels(recovered),
                        unavailableNote(rep));
                return;
            }
            String unavail = unavailableNote(rep);
            if (!unavail.isEmpty()) {
                post(app, allowToast, SIG_UNAVAILABLE,
                        "正在保活 " + rep.aliveCount + " 个服务", unavail);
            }
        } finally {
            flushJobCallbacks();
        }
    }

    /** 更新状态；提示只看"相对上次真正提示过的状态"是否变化 */
    private static void post(final Context ctx, boolean allowToast, String sig, String text, String extra) {
        lastSig = sig;
        summary = text;
        detail = extra == null ? "" : extra;
        notifyStatusListener();
        if (quiet(sig)) {
            lastToastSig = sig;
            return;
        }
        if (!allowToast) {
            return;
        }
        if (sig.equals(lastToastSig)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastToastAt < TOAST_GAP_MS) {
            return;
        }
        lastToastAt = now;
        lastToastSig = sig;
        final String msg = detail.isEmpty() ? text : text + " · " + detail;
        main().post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 只更新状态，不弹 toast（正常态 / 进行态） */
    private static void postQuiet(String sig, String text, String extra) {
        lastSig = sig;
        summary = text;
        detail = extra == null ? "" : extra;
        notifyStatusListener();
    }

    private static void notifyStatusListener() {
        final StatusListener l = statusListener;
        if (l != null) {
            main().post(new Runnable() {
                @Override
                public void run() {
                    try {
                        l.onStatusChanged();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    }

    private static void flushJobCallbacks() {
        if (rebinding || verifyPending || jobCompletionCallbacks.isEmpty()) {
            return;
        }
        List<Runnable> list = new ArrayList<Runnable>(jobCompletionCallbacks);
        jobCompletionCallbacks.clear();
        for (Runnable r : list) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 自愈入口：把上次遗留的"已摘掉、未写回"目标补回系统设置。
     * 调用点：DaemonService.onCreate、每次 check()、KeepAliveJobService、BootReceiver。
     */
    static synchronized void selfHeal(Context ctx) {
        if (ctx == null) {
            return;
        }
        Context app = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        try {
            selfHeal(app, new Prefs(app));
        } catch (Throwable ignored) {
        }
    }

    private static void selfHeal(Context app, Prefs prefs) {
        String pending;
        try {
            pending = prefs.pendingRebind();
        } catch (Throwable t) {
            return;
        }
        if (pending.isEmpty()) {
            return;
        }
        if (A11y.writeMerged(app, pending)) {
            if (!Health.masterOn(app)) {
                A11y.ensureMasterOn(app);
            }
            prefs.clearPendingRebind();
            postQuiet(lastSig.isEmpty() ? SIG_RECOVER : lastSig,
                    "已补回上次中断的 " + A11y.split(pending).size() + " 个目标",
                    detail);
        }
    }

    /** 这些状态不提示：稳定运行、未启动、写回进行中、重绑进行中 */
    private static boolean quiet(String sig) {
        return SIG_OK.equals(sig) || SIG_EMPTY.equals(sig) || SIG_WRITING.equals(sig)
                || SIG_REBIND.equals(sig);
    }

    private static Handler main() {
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
        }
        return handler;
    }
}

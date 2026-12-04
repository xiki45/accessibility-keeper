package com.accessibilitymanager;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 保活目标的健康诊断。
 *
 * 只做"判定"，不做"动作"——判定结果交给 KeepAlive 状态机决定写回 / 剔除 / 退避。
 *
 * 判定顺序（先判死，避免为死目标反复写设置，这正是旧版 toast 刷屏的根因）：
 *   1. 目标包已卸载                      → GONE_UNINSTALLED（永久剔除）
 *   2. 包在，但无障碍服务已不存在/被禁用 → GONE_COMPONENT（由用户在界面清理）
 *   3. 应用处于 force-stop 状态          → SUSPENDED（不写不删，打开一次应用即恢复）
 *   4. 服务正常，但设置串里没有           → NEED_WRITE（写回）
 *   5. 设置串里有，但服务没跑起来         → NOT_RUNNING（主动重绑）；多目标同时掉线则降级为 SUPPRESSED
 *   6. 其余                               → OK
 */
final class Health {

    static final int OK = 0;
    static final int NEED_WRITE = 1;
    static final int NOT_RUNNING = 2;
    /** 包已卸载：可确定，直接剔除 */
    static final int GONE_UNINSTALLED = 3;
    /** 应用被 force-stop 停用，打开一次该应用即可恢复 */
    static final int SUSPENDED = 4;
    /** 包在，但无障碍服务确实不存在了（组件被移除或禁用），基本不可恢复 */
    static final int GONE_COMPONENT = 5;
    /** 多个目标同时掉线，疑似系统级抑制（UiAutomation / 框架重建），本轮不摘写 */
    static final int SUPPRESSED = 6;

    /** 无障碍总开关（Settings.Secure.ACCESSIBILITY_ENABLED） */
    static final String KEY_MASTER = "accessibility_enabled";

    /**
     * 开机宽限：刚开机时各服务还在陆续 Bind，这段时间既不判掉线、也不摘写。
     * 用 {@link SystemClock#elapsedRealtime()} 当"开机时长"的近似值。
     */
    static final long BOOT_GRACE_MS = 8 * 60 * 1000L;

    static final class Entry {
        final String id;    // 原始写法，可能带 "." 简写
        final String key;   // 规范化后的 pkg/全类名
        final String pkg;
        String label;
        int state = OK;
        String detail = "";

        Entry(String id) {
            this.id = id;
            this.key = canon(id);
            int slash = id.indexOf('/');
            this.pkg = slash > 0 ? id.substring(0, slash) : id;
            this.label = this.pkg;
        }

        /** 已卸载：唯一会被自动剔除的状态 */
        boolean dead() {
            return state == GONE_UNINSTALLED;
        }

        /** 不可写回（失效 / 停用），但保留在保活列表里等它恢复 */
        boolean unwritable() {
            return state == GONE_UNINSTALLED || state == GONE_COMPONENT
                    || state == SUSPENDED;
        }
    }

    static final class Report {
        final List<Entry> entries = new ArrayList<>();
        /** 去掉不可写目标后的 wanted 串 */
        String aliveWanted = "";
        int aliveCount;
        int ok;
        int needWrite;
        int notRunning;
        int uninstalled;
        int goneComponent;
        int suspended;
        int suppressed;
        boolean a11yOn = true;

        int dead() {
            return uninstalled;
        }

        /** 已失效（不可恢复）的条目，供"清理"用 */
        Set<String> goneKeys() {
            Set<String> out = new HashSet<String>();
            for (Entry e : entries) {
                if (e.state == GONE_UNINSTALLED || e.state == GONE_COMPONENT) {
                    out.add(e.key);
                }
            }
            return out;
        }

        Set<String> deadKeys() {
            Set<String> out = new HashSet<String>();
            for (Entry e : entries) {
                if (e.dead()) {
                    out.add(e.key);
                }
            }
            return out;
        }

        /**
         * 保活列表该保留的项：只剔"应用已卸载"这种确定性死亡。
         * SUSPENDED / GONE_COMPONENT 是临时状态或待用户确认，必须留在列表里等它恢复，
         * 否则用户只是暂时停用了某个应用，目标就被永久移出保活列表。
         */
        String keptWanted() {
            StringBuilder sb = new StringBuilder();
            for (Entry e : entries) {
                if (e.state == GONE_UNINSTALLED) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(':');
                }
                sb.append(e.id);
            }
            return sb.toString();
        }

        String labels(int want) {
            return join(want, false);
        }

        String deadLabels() {
            return join(-1, true);
        }

        private String join(int want, boolean dead) {
            StringBuilder sb = new StringBuilder();
            for (Entry e : entries) {
                boolean hit = dead ? e.dead() : e.state == want;
                if (!hit) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append("、");
                }
                sb.append(e.label == null || e.label.isEmpty() ? e.pkg : e.label);
            }
            return sb.length() == 0 ? "目标服务" : sb.toString();
        }
    }

    private Health() {
    }

    /** 规范化成 pkg/全类名，用来比较两种写法（pkg/.Cls 与 pkg/pkg.Cls）。 */
    static String canon(String id) {
        if (id == null) {
            return "";
        }
        String s = id.trim();
        int slash = s.indexOf('/');
        if (slash <= 0) {
            return s;
        }
        String pkg = s.substring(0, slash).trim();
        String cls = s.substring(slash + 1).trim();
        if (cls.startsWith(".")) {
            cls = pkg + cls;
        } else if (cls.indexOf('.') < 0) {
            cls = pkg + "." + cls;
        }
        return pkg + "/" + cls;
    }

    static Report inspect(Context ctx, String wanted) {
        Report r = new Report();
        List<String> ids = A11y.split(wanted);
        r.a11yOn = masterOn(ctx);
        if (ids.isEmpty()) {
            return r;
        }
        boolean allowNotRunning = SystemClock.elapsedRealtime() >= BOOT_GRACE_MS;

        Set<String> wantedKeys = new HashSet<String>();
        for (String id : ids) {
            wantedKeys.add(canon(id));
        }
        Map<String, String> installed = installedMap(ctx, wantedKeys);   // canon -> label
        Set<String> running = runningKeys(ctx);                          // canon
        String currentRaw = A11y.currentOrFail(ctx);
        Set<String> inSetting = canonSet(currentRaw);
        PackageManager pm = ctx.getPackageManager();

        for (String id : ids) {
            Entry e = new Entry(id);
            judge(pm, e, installed, running, inSetting, r.a11yOn, allowNotRunning);
            r.entries.add(e);
        }

        // 多个目标同时"掉线"更像是系统级抑制（UiAutomation 抓取、无障碍框架重建、
        // 用户刚关总开关），这时逐个摘写会把所有目标一起打断。这一轮改为 SUPPRESSED 不动作。
        int missing = 0;
        for (Entry e : r.entries) {
            if (e.state == NOT_RUNNING) {
                missing++;
            }
        }
        if (missing > 1) {
            for (Entry e : r.entries) {
                if (e.state == NOT_RUNNING) {
                    e.state = SUPPRESSED;
                    e.detail = "多个目标同时掉线，疑似系统级抑制，暂不重绑";
                }
            }
        }

        StringBuilder alive = new StringBuilder();
        for (Entry e : r.entries) {
            switch (e.state) {
                case NEED_WRITE:
                    r.needWrite++;
                    break;
                case NOT_RUNNING:
                    r.notRunning++;
                    break;
                case GONE_UNINSTALLED:
                    r.uninstalled++;
                    break;
                case GONE_COMPONENT:
                    r.goneComponent++;
                    break;
                case SUSPENDED:
                    r.suspended++;
                    break;
                case SUPPRESSED:
                    r.suppressed++;
                    break;
                default:
                    r.ok++;
                    break;
            }
            if (!e.unwritable()) {
                r.aliveCount++;
                if (alive.length() > 0) {
                    alive.append(':');
                }
                alive.append(e.id);
            }
        }
        r.aliveWanted = alive.toString();
        return r;
    }

    // ---------------------------------------------------------------- 判定

    private static void judge(PackageManager pm, Entry e, Map<String, String> installed,
                              Set<String> running, Set<String> inSetting, boolean a11yOn,
                              boolean allowNotRunning) {
        String label = installed.get(e.key);
        if (label != null) {
            if (!label.isEmpty()) {
                e.label = label;
            }
        } else if (e.id.indexOf('/') <= 0) {
            // 非标准条目（没有 "/"）：原样保留，不参与死活判定
            e.state = inSetting.contains(e.key) ? OK : NEED_WRITE;
            e.detail = "非标准条目";
            return;
        } else if (!pkgInstalled(pm, e.pkg)) {
            e.state = GONE_UNINSTALLED;
            e.detail = "应用已卸载";
            return;
        } else if (!resolves(pm, e)) {
            e.state = GONE_COMPONENT;
            e.detail = "无障碍服务已不存在";
            return;
        } else if (componentDisabled(pm, e)) {
            e.state = GONE_COMPONENT;
            e.detail = "无障碍服务已被禁用";
            return;
        }

        // 被 force-stop 的应用：即使写进设置系统也不会 Bind 它。
        // 必须在 NEED_WRITE 与 NOT_RUNNING 之前判定，避免徒劳写回或摘写循环，
        // 也避免写回后 verify() 把 SUSPENDED 误报为"已恢复"。
        if (isStopped(pm, e.pkg)) {
            e.state = SUSPENDED;
            e.detail = "应用处于停用状态（force-stop），打开一次该应用即可恢复";
            return;
        }

        // [A5] 走到这里说明：包在、组件在、组件没被禁用、应用未 force-stop。
        // 不再把"不在 getInstalledAccessibilityServiceList() 里"当成不可用，
        // 避免 AMS 枚举抖动导致保活静默停写。
        if (!inSetting.contains(e.key)) {
            e.state = NEED_WRITE;
            e.detail = "已被系统关闭";
            return;
        }

        // 运行集合为空时需区分两种情况：
        //   - 系统里启用了多个服务但全部没跑 → 更可能是 UiAutomation / 系统级抑制，不判掉线；
        //   - 系统里仅启用了这 1 个服务且它没跑 → 放行判 NOT_RUNNING（再由 KeepAlive 20s 两轮确认防抖），
        //     否则单服务场景下掉线重绑永远无法触发。
        // 开机后 8 分钟内同样不判：各服务还在陆续 Bind。
        boolean canJudgeNotRunning = !running.isEmpty() || inSetting.size() == 1;
        if (a11yOn && allowNotRunning && canJudgeNotRunning && !running.contains(e.key)) {
            e.state = NOT_RUNNING;
            e.detail = "已启用但未运行";
            return;
        }
        e.state = OK;
        e.detail = "正常";
    }

    /**
     * [A5] 组件是否被显式禁用（`pm disable` / 用户停用）。
     */
    private static boolean componentDisabled(PackageManager pm, Entry e) {
        int slash = e.key.indexOf('/');
        if (slash <= 0) {
            return false;
        }
        try {
            int state = pm.getComponentEnabledSetting(
                    new ComponentName(e.pkg, e.key.substring(slash + 1)));
            return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 组件本身还能不能解析 */
    private static boolean resolves(PackageManager pm, Entry e) {
        int slash = e.key.indexOf('/');
        if (slash <= 0) {
            return false;
        }
        String cls = e.key.substring(slash + 1);
        try {
            return pm.getServiceInfo(new ComponentName(e.pkg, cls), 0) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isStopped(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return (ai.flags & ApplicationInfo.FLAG_STOPPED) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean pkgInstalled(PackageManager pm, String pkg) {
        try {
            pm.getApplicationInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException nf) {
            return false;
        } catch (Throwable t) {
            // 可见性受限时不下"已卸载"的死判，交给组件判定
            return true;
        }
    }

    /**
     * 已安装且可用的无障碍服务：canon -> 展示名。
     * 只对保活列表里的项取名称，避免每 30 秒为全部服务加载 label。
     */
    private static Map<String, String> installedMap(Context ctx, Set<String> wantedKeys) {
        Map<String, String> out = new HashMap<String, String>();
        try {
            AccessibilityManager am =
                    (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) {
                return out;
            }
            List<AccessibilityServiceInfo> list = am.getInstalledAccessibilityServiceList();
            if (list == null) {
                return out;
            }
            PackageManager pm = ctx.getPackageManager();
            for (AccessibilityServiceInfo info : list) {
                if (info == null) {
                    continue;
                }
                String id = info.getId();
                if (id == null || id.isEmpty()) {
                    continue;
                }
                String key = canon(id);
                if (!wantedKeys.contains(key)) {
                    continue;
                }
                String label = A11y.resolveLabel(pm, info.getResolveInfo(), "");
                out.put(key, label);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 真正在跑的无障碍服务。系统只会返回已 bind 成功的服务，
     * 所以"在设置里但不在这个集合"= 没能起来。
     */
    private static Set<String> runningKeys(Context ctx) {
        Set<String> out = new HashSet<String>();
        try {
            AccessibilityManager am =
                    (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) {
                return out;
            }
            List<AccessibilityServiceInfo> list =
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            if (list == null) {
                return out;
            }
            for (AccessibilityServiceInfo info : list) {
                if (info == null) {
                    continue;
                }
                String id = info.getId();
                if (id != null && !id.isEmpty()) {
                    out.add(canon(id));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static boolean masterOn(Context ctx) {
        try {
            return Settings.Secure.getInt(ctx.getContentResolver(), KEY_MASTER, 0) == 1;
        } catch (Throwable t) {
            return true;   // 读不到就不当作问题
        }
    }

    private static Set<String> canonSet(String raw) {
        Set<String> out = new HashSet<String>();
        for (String s : A11y.split(raw)) {
            out.add(canon(s));
        }
        return out;
    }
}

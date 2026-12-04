package com.accessibilitymanager;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 无障碍服务枚举 + enabled_accessibility_services 安全读写。
 *
 * 所有写操作都带 try-catch：写系统设置需要 WRITE_SECURE_SETTINGS，
 * 权限缺失时返回 false 让 UI 提示，绝不抛到调用方。
 */
final class A11y {

    static final String KEY = "enabled_accessibility_services";

    static final class Item {
        final String id;      // pkg/cls
        final String label;   // 应用名 / 服务名
        final String pkg;

        Item(String id, String label, String pkg) {
            this.id = id;
            this.label = label;
            this.pkg = pkg;
        }
    }

    private A11y() {
    }

    /** 是否持有写系统设置的权限（adb pm grant 或 root 授予） */
    static boolean canWrite(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 统一解析无障碍服务的展示名称（列表与健康诊断共用）。
     *
     * 同时存在应用名与服务名且不同时显示为「应用名 · 服务名」，
     * 既方便辨认同一应用下的多个无障碍服务，也保持列表与通知/卡片文案一致。
     */
    static String resolveLabel(PackageManager pm, ResolveInfo ri, String fallback) {
        if (ri == null) {
            return fallback;
        }
        String appName = "";
        String svcName = "";
        try {
            if (ri.serviceInfo != null && ri.serviceInfo.applicationInfo != null) {
                CharSequence cs = ri.serviceInfo.applicationInfo.loadLabel(pm);
                if (cs != null) {
                    appName = cs.toString().trim();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            CharSequence cs = ri.loadLabel(pm);
            if (cs != null) {
                svcName = cs.toString().trim();
            }
        } catch (Throwable ignored) {
        }
        if (!appName.isEmpty() && !svcName.isEmpty()) {
            if (svcName.equals(appName) || svcName.contains(appName)) {
                return svcName;
            }
            if (appName.contains(svcName)) {
                return appName;
            }
            return appName + " · " + svcName;
        }
        if (!svcName.isEmpty()) {
            return svcName;
        }
        if (!appName.isEmpty()) {
            return appName;
        }
        return fallback;
    }

    /** 枚举设备上所有已安装的无障碍服务 */
    static List<Item> listServices(Context ctx) {
        List<Item> out = new ArrayList<>();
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
                String pkg = "";
                int slash = id.indexOf('/');
                if (slash > 0) {
                    pkg = id.substring(0, slash);
                }
                String label = resolveLabel(pm, info.getResolveInfo(), id);
                out.add(new Item(id, label, pkg));
            }
        } catch (Throwable ignored) {
            // 枚举失败不影响主流程
        }
        return out;
    }

    /**
     * 读取当前系统里启用的无障碍服务串。
     *
     * <p>注意区分两种情况：
     * <ul>
     *   <li>SettingsProvider 正常返回 {@code null}（设备从未开过无障碍或已全部清空）→ 返回 {@code ""}；</li>
     *   <li>读取过程抛出异常（SettingsProvider 不可用 / 权限或 Binder 故障）→ 返回 {@code null}。</li>
     * </ul>
     * </p>
     */
    static String currentOrFail(Context ctx) {
        try {
            String val = Settings.Secure.getString(ctx.getContentResolver(), KEY);
            return val == null ? "" : val;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前系统里启用的无障碍服务串（读取失败时返回 null） */
    static String current(Context ctx) {
        return currentOrFail(ctx);
    }

    /** 确保无障碍总开关为开启状态（用于摘空重绑或自愈写回后的联动恢复） */
    static boolean ensureMasterOn(Context ctx) {
        if (!canWrite(ctx)) {
            return false;
        }
        try {
            return Settings.Secure.putInt(ctx.getContentResolver(), Health.KEY_MASTER, 1);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 写回 enabled_accessibility_services，失败返回 false（拒绝把整串写空，见下） */
    static boolean write(Context ctx, String value) {
        return write(ctx, value, false);
    }

    /**
     * [A9] 唯一写入口的最终闸门。
     *
     * <p>`allowEmpty=false`（默认）时**拒绝把整串写成空**：那样等于一次把设备上所有
     * 无障碍服务全关掉，而调用方多半只是"某个目标没找到"。只有重绑流程在确认
     * "当前启用的项全部就是本次要摘的目标"时才显式传 true —— 那种情况下清空是
     * 清 crashed 标记的必要动作，且 700ms 后会写回。</p>
     */
    static boolean write(Context ctx, String value, boolean allowEmpty) {
        // null 会被 SettingsProvider 当成"清空"，必须挡住
        if (value == null || !canWrite(ctx)) {
            return false;
        }
        if (value.isEmpty() && !allowEmpty) {
            return false;
        }
        try {
            return Settings.Secure.putString(ctx.getContentResolver(), KEY, value);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 唯一的写入口：读当前串 → 合并 wanted（剔除 exclude）→ 写回。
     *
     * 关键约束：当前串读取异常（{@link #currentOrFail} 返回 null）时**一律不写**。
     * 而 SettingsProvider 正常返回 null（当前无任何启用的服务）会被视为 ""，允许首次写入。
     *
     * @return true 表示写入成功或目标内容已一致无需写入
     */
    static boolean writeMerged(Context ctx, String wanted, Set<String> exclude) {
        return writeMerged(ctx, wanted, exclude, false);
    }

    static boolean writeMerged(Context ctx, String wanted, Set<String> exclude, boolean allowEmpty) {
        String current = currentOrFail(ctx);
        if (current == null) {
            return false;
        }
        String merged = mergeExcept(current, wanted, exclude);
        if (merged.equals(current)) {
            return true;
        }
        return write(ctx, merged, allowEmpty);
    }

    static boolean writeMerged(Context ctx, String wanted) {
        return writeMerged(ctx, wanted, null);
    }

    /**
     * 把 wanted 里缺失的项合并进 current，保持原有顺序、去重、去掉 null 与 "null"。
     */
    static String merge(String current, String wanted) {
        return mergeExcept(current, wanted, null);
    }

    /**
     * 同上，但剔除 exclude 里的项（按 Health.canon 规范化后比较）。
     *
     * 去重和"已存在就沿用系统里的写法"都按规范化 key 走：
     * 同一个服务可能被写成 pkg/.Cls 或 pkg/pkg.Cls，混着比对会重复追加，
     * 造成"写了一次又一次"的假故障。
     */
    static String mergeExcept(String current, String wanted, Set<String> exclude) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String s : split(current)) {
            String key = Health.canon(s);
            if (exclude != null && exclude.contains(key)) {
                continue;
            }
            if (seen.add(key)) {
                out.add(s);
            }
        }
        for (String s : split(wanted)) {
            String key = Health.canon(s);
            if (exclude != null && exclude.contains(key)) {
                continue;
            }
            if (seen.add(key)) {
                out.add(s);
            }
        }
        return join(out);
    }

    /** 判断 wanted 里的项是否已经全部包含在 current 里（按规范化 key） */
    static boolean containsAll(String current, String wanted) {
        Set<String> have = new LinkedHashSet<>();
        for (String s : split(current)) {
            have.add(Health.canon(s));
        }
        for (String s : split(wanted)) {
            if (!have.contains(Health.canon(s))) {
                return false;
            }
        }
        return true;
    }

    static String join(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (String s : ids) {
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(s);
        }
        return sb.toString();
    }

    static List<String> split(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String s : raw.split(":")) {
            String t = s.trim();
            if (!t.isEmpty() && !"null".equals(t)) {
                out.add(t);
            }
        }
        return out;
    }
}

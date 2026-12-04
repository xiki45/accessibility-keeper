package com.accessibilitymanager;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 配置存储。
 *
 * 关键点：全部写在 device-protected storage（DP storage）里。
 * 这样在 direct-boot 阶段（用户还没解锁）也能读到，不会再出现
 * "SharedPreferences in credential encrypted storage are not available" 崩溃。
 */
final class Prefs {

    private static final String FILE = "config";
    private static final String KEY_DAEMON = "daemon";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_BOOT = "boot";
    private static final String KEY_TOAST = "toast";
    private static final String KEY_PENDING_REBIND = "pending_rebind";
    private static final String KEY_MONET = "monet";
    private static final String KEY_SEED = "seed";
    private static final String KEY_NIGHT = "night";
    private static final String KEY_WALLPAPER_SEED = "wallpaper_seed";

    private final SharedPreferences sp;

    Prefs(Context ctx) {
        Context base = ctx.isDeviceProtectedStorage() ? ctx : ctx.createDeviceProtectedStorageContext();
        sp = base.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 需要保活的无障碍服务 id 列表，格式 "pkg/cls:pkg/cls" */
    String daemon() {
        return sp.getString(KEY_DAEMON, "");
    }

    void setDaemon(String value) {
        sp.edit().putString(KEY_DAEMON, value == null ? "" : value).apply();
    }

    boolean enabled() {
        return sp.getBoolean(KEY_ENABLED, false);
    }

    void setEnabled(boolean value) {
        sp.edit().putBoolean(KEY_ENABLED, value).apply();
    }

    boolean boot() {
        return sp.getBoolean(KEY_BOOT, true);
    }

    void setBoot(boolean value) {
        sp.edit().putBoolean(KEY_BOOT, value).apply();
    }

    boolean toast() {
        return sp.getBoolean(KEY_TOAST, true);
    }

    void setToast(boolean value) {
        sp.edit().putBoolean(KEY_TOAST, value).apply();
    }

    /**
     * 已从系统设置里摘掉、但还没写回的目标（"重绑"的中途状态）。
     *
     * 必须用 commit() 同步落盘：摘除动作一旦生效就是持久的，
     * 若这个补偿记录只活在内存里，进程被杀 / 设备重启 / Doze 冻结定时器后，
     * 目标会永远停在"已摘掉未写回"，用户的无障碍服务就是这么被弄丢的。
     */
    String pendingRebind() {
        return sp.getString(KEY_PENDING_REBIND, "");
    }

    /**
     * [A4] 返回是否真的落盘。commit() 会失败（磁盘满 / 存储异常），而这条记录是
     * "我已把目标摘掉、还需要补回"的唯一凭据 —— 没落盘就不能摘，否则目标会永久
     * 停在"已摘掉、没人知道"的状态。
     */
    boolean setPendingRebind(String ids) {
        return sp.edit().putString(KEY_PENDING_REBIND, ids == null ? "" : ids).commit();
    }

    void clearPendingRebind() {
        if (!pendingRebind().isEmpty()) {
            sp.edit().remove(KEY_PENDING_REBIND).commit();
        }
    }

    // ------------------------------------------------------------ 外观

    /** 是否跟随系统/壁纸取色（莫奈）；false 时用下面手选的种子色 */
    boolean monet() {
        return sp.getBoolean(KEY_MONET, true);
    }

    void setMonet(boolean value) {
        sp.edit().putBoolean(KEY_MONET, value).apply();
    }

    /** 手选种子色；0 表示未选 */
    int seed() {
        return sp.getInt(KEY_SEED, 0);
    }

    void setSeed(int color) {
        sp.edit().putInt(KEY_SEED, color).apply();
    }

    /** 0 跟随系统，1 强制浅色，2 强制深色 */
    int night() {
        return sp.getInt(KEY_NIGHT, Monet.NIGHT_FOLLOW);
    }

    void setNight(int mode) {
        sp.edit().putInt(KEY_NIGHT, mode).apply();
    }

    /** 缓存从壁纸里取到的种子色，避免每次启动都去解码壁纸 */
    int wallpaperSeed() {
        return sp.getInt(KEY_WALLPAPER_SEED, 0);
    }

    void setWallpaperSeed(int color) {
        sp.edit().putInt(KEY_WALLPAPER_SEED, color).apply();
    }
}

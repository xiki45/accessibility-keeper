package com.accessibilitymanager;

import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Build;

/**
 * 莫奈取色的 Android 侧：定种子色、读系统色调盘、取壁纸主色、缓存结果。
 *
 * <p>三条路径，优先级从高到低：
 * <ol>
 *   <li><b>系统色调盘</b>（Android 12+）：直接读 {@code android.R.color.system_accent1_*}
 *       等 78 个档位 —— 这就是系统设置里那套莫奈色，一档不差；</li>
 *   <li><b>壁纸主色</b>（旧版本）：把壁纸缩到 48×48，按 OKLCH 彩度加权做色相直方图，
 *       取权重最高的色相作为种子，再用 {@link MonetEngine.Palettes#fromSeed(int)} 生成；</li>
 *   <li><b>固定色板 / 内置默认</b>：用户手选种子色，或壁纸读不到（部分 ROM 限制）时兜底。</li>
 * </ol>
 *
 * <p>取色结果按「模式 + 种子」做进程内缓存；壁纸取色结果同时落到 Prefs，
 * 这样第二次启动不再解码壁纸（getDrawable 是跨进程 + 解码，主线程上很贵）。</p>
 */
final class Monet {

    static final int DEFAULT_SEED = 0xFF2E7D32;

    /** 取色来源，界面里用来显示来源文案 */
    static final int SOURCE_SYSTEM = 0;
    static final int SOURCE_WALLPAPER = 1;
    static final int SOURCE_CUSTOM = 2;
    static final int SOURCE_DEFAULT = 3;

    /** 固定色板（种子色）：竹青 / 青瓷 / 靛蓝 / 藤紫 / 玫瑰 / 琥珀 / 石墨 / 赤陶 */
    static final int[] PRESETS = {
            0xFF2E7D32, 0xFF00838F, 0xFF3F51B5, 0xFF7B4FA8,
            0xFFC2185B, 0xFFB26A00, 0xFF4A5568, 0xFF8C4A2F
    };

    static final int NIGHT_FOLLOW = 0;
    static final int NIGHT_LIGHT = 1;
    static final int NIGHT_DARK = 2;

    private static String cacheKey;
    private static MonetEngine.Palettes cachedPalettes;
    private static int cachedSource = SOURCE_DEFAULT;
    private static int cachedSeed = DEFAULT_SEED;

    private Monet() {
    }

    // ------------------------------------------------------------- 对外入口

    static boolean isDark(Context ctx) {
        Prefs prefs = new Prefs(ctx);
        int mode = prefs.night();
        if (mode == NIGHT_DARK) {
            return true;
        }
        if (mode == NIGHT_LIGHT) {
            return false;
        }
        return (ctx.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    static MonetEngine.Scheme scheme(Context ctx, boolean dark) {
        return MonetEngine.Scheme.of(palettes(ctx, true), dark);
    }

    /**
     * 不触发壁纸解码的取色：给开机广播 / 前台服务这类"启动路径"用。
     *
     * <p>壁纸取色要 getDrawable + 解码，放在服务或广播的主线程上就是一次 ANR 风险
     * （尤其是刚开机时）。这里只吃系统色调盘或已缓存的种子，都没有就用内置默认色，
     * 界面下次启动自然会用真实取色覆盖。</p>
     */
    static MonetEngine.Scheme quickScheme(Context ctx, boolean dark) {
        return MonetEngine.Scheme.of(palettes(ctx, false), dark);
    }

    /** 当前生效的干净种子色（用于界面显示色点） */
    static int seed(Context ctx) {
        palettes(ctx, true);
        return cachedSeed;
    }

    static int source(Context ctx) {
        palettes(ctx, true);
        return cachedSource;
    }

    static String sourceLabel(Context ctx) {
        switch (source(ctx)) {
            case SOURCE_SYSTEM:
                return "系统动态取色";
            case SOURCE_WALLPAPER:
                return "壁纸取色";
            case SOURCE_CUSTOM:
                return "固定色板";
            default:
                return "默认配色";
        }
    }

    /** 主题/深色/取色方式变更后清缓存 */
    static void invalidate() {
        cacheKey = null;
        cachedPalettes = null;
    }

    // ------------------------------------------------------------- 色调盘

    private static MonetEngine.Palettes palettes(Context ctx, boolean allowWallpaper) {
        Prefs prefs = new Prefs(ctx);
        boolean monet = prefs.monet();
        int fixed = prefs.seed();
        int wpSeed = monet ? prefs.wallpaperSeed() : 0;
        int sysFp = monet ? systemFingerprint(ctx) : 0;
        String key = (monet ? "auto" : "fixed") + "/" + fixed + "/" + wpSeed + "/" + sysFp;
        if (cachedPalettes != null && key.equals(cacheKey)) {
            return cachedPalettes;
        }

        MonetEngine.Palettes palettes;
        int source;
        int seed;

        if (!monet) {
            seed = fixed != 0 ? fixed : DEFAULT_SEED;
            palettes = MonetEngine.Palettes.fromSeed(seed);
            source = fixed != 0 ? SOURCE_CUSTOM : SOURCE_DEFAULT;
        } else {
            MonetEngine.Palettes system = systemPalettes(ctx);
            if (system != null) {
                palettes = system;
                source = SOURCE_SYSTEM;
                seed = system.a1(50);
            } else {
                int cached = wpSeed;
                if (cached != 0) {
                    seed = cached;
                    source = SOURCE_WALLPAPER;
                } else if (allowWallpaper) {
                    seed = seedFromWallpaper(ctx);
                    if (seed != 0) {
                        prefs.setWallpaperSeed(seed);
                        source = SOURCE_WALLPAPER;
                        key = "auto/" + fixed + "/" + seed + "/" + sysFp;
                    } else {
                        seed = DEFAULT_SEED;
                        source = SOURCE_DEFAULT;
                    }
                } else {
                    // 启动路径上不解码壁纸：先用默认色，界面启动时再取真色
                    seed = DEFAULT_SEED;
                    source = SOURCE_DEFAULT;
                    cacheKey = null;
                    cachedPalettes = null;
                    return MonetEngine.Palettes.fromSeed(seed);
                }
                palettes = MonetEngine.Palettes.fromSeed(seed);
            }
        }

        cacheKey = key;
        cachedPalettes = palettes;
        cachedSource = source;
        cachedSeed = seed;
        return palettes;
    }

    /** 轻量的系统莫奈指纹：进程常驻期间系统换壁纸/主题色时能立刻使缓存失效 */
    private static int systemFingerprint(Context ctx) {
        if (Build.VERSION.SDK_INT < 31) {
            return 0;
        }
        try {
            Resources res = ctx.getResources();
            int a1 = res.getColor(android.R.color.system_accent1_500, null);
            int n1 = res.getColor(android.R.color.system_neutral1_500, null);
            return a1 ^ Integer.rotateLeft(n1, 13);
        } catch (Throwable t) {
            return 0;
        }
    }

    // ------------------------------------------------------- 系统色调盘

    private static final int[] ACCENT1 = {
            android.R.color.system_accent1_0, android.R.color.system_accent1_10,
            android.R.color.system_accent1_50, android.R.color.system_accent1_100,
            android.R.color.system_accent1_200, android.R.color.system_accent1_300,
            android.R.color.system_accent1_400, android.R.color.system_accent1_500,
            android.R.color.system_accent1_600, android.R.color.system_accent1_700,
            android.R.color.system_accent1_800, android.R.color.system_accent1_900,
            android.R.color.system_accent1_1000
    };
    private static final int[] ACCENT2 = {
            android.R.color.system_accent2_0, android.R.color.system_accent2_10,
            android.R.color.system_accent2_50, android.R.color.system_accent2_100,
            android.R.color.system_accent2_200, android.R.color.system_accent2_300,
            android.R.color.system_accent2_400, android.R.color.system_accent2_500,
            android.R.color.system_accent2_600, android.R.color.system_accent2_700,
            android.R.color.system_accent2_800, android.R.color.system_accent2_900,
            android.R.color.system_accent2_1000
    };
    private static final int[] ACCENT3 = {
            android.R.color.system_accent3_0, android.R.color.system_accent3_10,
            android.R.color.system_accent3_50, android.R.color.system_accent3_100,
            android.R.color.system_accent3_200, android.R.color.system_accent3_300,
            android.R.color.system_accent3_400, android.R.color.system_accent3_500,
            android.R.color.system_accent3_600, android.R.color.system_accent3_700,
            android.R.color.system_accent3_800, android.R.color.system_accent3_900,
            android.R.color.system_accent3_1000
    };
    private static final int[] NEUTRAL1 = {
            android.R.color.system_neutral1_0, android.R.color.system_neutral1_10,
            android.R.color.system_neutral1_50, android.R.color.system_neutral1_100,
            android.R.color.system_neutral1_200, android.R.color.system_neutral1_300,
            android.R.color.system_neutral1_400, android.R.color.system_neutral1_500,
            android.R.color.system_neutral1_600, android.R.color.system_neutral1_700,
            android.R.color.system_neutral1_800, android.R.color.system_neutral1_900,
            android.R.color.system_neutral1_1000
    };
    private static final int[] NEUTRAL2 = {
            android.R.color.system_neutral2_0, android.R.color.system_neutral2_10,
            android.R.color.system_neutral2_50, android.R.color.system_neutral2_100,
            android.R.color.system_neutral2_200, android.R.color.system_neutral2_300,
            android.R.color.system_neutral2_400, android.R.color.system_neutral2_500,
            android.R.color.system_neutral2_600, android.R.color.system_neutral2_700,
            android.R.color.system_neutral2_800, android.R.color.system_neutral2_900,
            android.R.color.system_neutral2_1000
    };
    private static final int[] ERROR = {
            android.R.color.system_error_0, android.R.color.system_error_10,
            android.R.color.system_error_50, android.R.color.system_error_100,
            android.R.color.system_error_200, android.R.color.system_error_300,
            android.R.color.system_error_400, android.R.color.system_error_500,
            android.R.color.system_error_600, android.R.color.system_error_700,
            android.R.color.system_error_800, android.R.color.system_error_900,
            android.R.color.system_error_1000
    };

    /** 读系统色调盘；Android 11 及以下或读取异常时返回 null，交给壁纸/固定色板兜底 */
    private static MonetEngine.Palettes systemPalettes(Context ctx) {
        if (Build.VERSION.SDK_INT < 31) {
            return null;
        }
        try {
            Resources res = ctx.getResources();
            int[] a1 = opaque(res, ACCENT1);
            int[] a2 = opaque(res, ACCENT2);
            int[] a3 = opaque(res, ACCENT3);
            int[] n1 = opaque(res, NEUTRAL1);
            int[] n2 = opaque(res, NEUTRAL2);
            // system_error_* 在较新的 Android（API 34/35）才公开，单独读取避免拖累 Android 12/13
            int[] err;
            try {
                err = opaque(res, ERROR);
            } catch (Throwable ignored) {
                err = MonetEngine.Palettes.defaultError();
            }
            return new MonetEngine.Palettes(a1, a2, a3, n1, n2, err);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int[] opaque(Resources res, int[] ids) {
        int[] out = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            out[i] = res.getColor(ids[i], null) | 0xFF000000;
        }
        return out;
    }

    // --------------------------------------------------------- 壁纸取色

    /**
     * 从壁纸里挑一个"有代表性的鲜艳色相"。
     *
     * <p>Android 8.1+ 优先走 {@link WallpaperManager#getWallpaperColors(int)}（无需存储权限、
     * 不解码壁纸）；拿不到时再降级缩到 48×48 做 OKLCH 彩度加权色相直方图 + 3 桶环形平滑，
     * 取最重窗口的圆均值作为种子。</p>
     */
    static int seedFromWallpaper(Context ctx) {
        WallpaperManager wm;
        try {
            wm = (WallpaperManager) ctx.getSystemService(Context.WALLPAPER_SERVICE);
        } catch (Throwable t) {
            return 0;
        }
        if (wm == null) {
            return 0;
        }
        if (Build.VERSION.SDK_INT >= 27) {
            int fromColors = seedFromWallpaperColors(wm);
            if (fromColors != 0) {
                return fromColors;
            }
        }
        Bitmap probe = null;
        Drawable wallpaper = null;
        try {
            wallpaper = wm.getDrawable();
            if (wallpaper == null) {
                return 0;
            }
            probe = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(probe);
            wallpaper.setBounds(0, 0, 48, 48);
            wallpaper.draw(canvas);
            return dominantHue(probe);
        } catch (Throwable t) {
            // 部分 ROM 对第三方应用限制 getWallpaper（SecurityException / OOM）
            return 0;
        } finally {
            if (probe != null) {
                probe.recycle();
            }
            if (wallpaper != null) {
                try {
                    wallpaper.setCallback(null);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static int seedFromWallpaperColors(WallpaperManager wm) {
        try {
            WallpaperColors colors = wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM);
            if (colors == null) {
                return 0;
            }
            Color[] candidates = {
                    colors.getPrimaryColor(),
                    colors.getSecondaryColor(),
                    colors.getTertiaryColor()
            };
            double bestChroma = 0.035;
            double[] bestLch = null;
            for (Color c : candidates) {
                if (c == null) {
                    continue;
                }
                double[] lch = ColorMath.oklchOf(c.toArgb());
                if (lch[1] > bestChroma) {
                    bestChroma = lch[1];
                    bestLch = lch;
                }
            }
            if (bestLch == null) {
                return 0;
            }
            double c = ColorMath.clamp(bestLch[1], 0.05, 0.16);
            double tone = ColorMath.clamp(bestLch[0] * 100.0, 35, 75);
            return ColorMath.tone(tone, c, bestLch[2]);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int dominantHue(Bitmap bitmap) {
        final int bins = 36;
        double[] weight = new double[bins];
        double[] cos = new double[bins];
        double[] sin = new double[bins];
        double[] chroma = new double[bins];
        double[] light = new double[bins];

        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int px = bitmap.getPixel(x, y);
                if (ColorMath.alpha(px) < 200) {
                    continue;
                }
                double[] lch = ColorMath.oklchOf(px);
                if (lch[0] < 0.24 || lch[0] > 0.93 || lch[1] < 0.035) {
                    continue;
                }
                int bin = (int) (lch[2] / (360.0 / bins)) % bins;
                double wgt = lch[1] * lch[1];
                weight[bin] += wgt;
                chroma[bin] += lch[1] * wgt;
                light[bin] += lch[0] * wgt;
                double rad = Math.toRadians(lch[2]);
                cos[bin] += Math.cos(rad) * wgt;
                sin[bin] += Math.sin(rad) * wgt;
            }
        }

        // 3 桶环形窗口（±15°）平滑，避免主色相落在 10° 桶边界时被一劈为二
        int best = -1;
        double bestScore = 0.12;
        for (int i = 0; i < bins; i++) {
            double score = weight[(i + bins - 1) % bins]
                    + weight[i]
                    + weight[(i + 1) % bins];
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        if (best < 0) {
            return 0;
        }
        double sumW = 0;
        double sumCos = 0;
        double sumSin = 0;
        double sumC = 0;
        double sumL = 0;
        for (int d = -1; d <= 1; d++) {
            int idx = (best + d + bins) % bins;
            sumW += weight[idx];
            sumCos += cos[idx];
            sumSin += sin[idx];
            sumC += chroma[idx];
            sumL += light[idx];
        }
        double hue = Math.toDegrees(Math.atan2(sumSin, sumCos));
        if (hue < 0) {
            hue += 360;
        }
        double c = ColorMath.clamp(sumC / sumW, 0.05, 0.16);
        double tone = ColorMath.clamp(sumL / sumW * 100.0, 35, 75);
        return ColorMath.tone(tone, c, hue);
    }
}

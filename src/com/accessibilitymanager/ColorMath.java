package com.accessibilitymanager;

/**
 * 色彩空间数学：sRGB ⇄ 线性光 ⇄ OKLab/OKLCH，外加"色调（tone）"生成与色域收敛。
 *
 * <p>为什么不用 android.graphics.Color / ColorUtils：本项目不依赖 AndroidX，而这些换算
 * 需要在 JVM 上离线验证（跑色板、算对比度、出预览图），因此全部用纯 Java 实现，
 * 本文件不 import 任何 android 类。</p>
 *
 * <p>坐标系说明：
 * <ul>
 *   <li><b>tone</b>：CIE L*（0 黑 → 100 白），与 Material 的 HCT tone 同义；</li>
 *   <li><b>chroma/hue</b>：OKLCH 的 C 与 H（C 为 0..0.4 量级，H 为角度）。</li>
 * </ul>
 * 生成 {{@link #tone(double, double, double, double)}} 时先由 L* 反解亮度 Y，再转 OKLab 的 L，
 * 保证明暗档位与 Material 一致（灰轴严格等距），色相/彩度则按需做色域收敛。</p>
 */
final class ColorMath {

    /** 色域判定的容差：留一点余量，避免浮点误差把可表示的颜色判成越界 */
    private static final double GAMUT_EPS = 6e-4;

    private ColorMath() {
    }

    // ------------------------------------------------------------ 基础换算

    static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** sRGB 分量（0..255）→ 线性光（0..1） */
    static double toLinear(int channel) {
        double c = channel / 255.0;
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** 线性光（0..1）→ sRGB 分量（0..255），自带夹紧 */
    static int toSrgb(double linear) {
        double c = linear <= 0.0031308 ? linear * 12.92 : 1.055 * Math.pow(linear, 1 / 2.4) - 0.055;
        int v = (int) Math.round(c * 255.0);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    static int rgb(int r, int g, int b) {
        return 0xFF000000 | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    static int alpha(int color) {
        return (color >>> 24) & 0xFF;
    }

    static int red(int color) {
        return (color >> 16) & 0xFF;
    }

    static int green(int color) {
        return (color >> 8) & 0xFF;
    }

    static int blue(int color) {
        return color & 0xFF;
    }

    static int withAlpha(int color, double alpha01) {
        int a = (int) Math.round(clamp(alpha01, 0, 1) * 255.0);
        return (a << 24) | (color & 0xFFFFFF);
    }

    /** 半透明前景叠在不透明背景上（sRGB 空间按 alpha 合成，与平台一致） */
    static int over(int fg, int bg) {
        double a = alpha(fg) / 255.0;
        if (a >= 0.999) {
            return fg;
        }
        int r = (int) Math.round(red(fg) * a + red(bg) * (1 - a));
        int g = (int) Math.round(green(fg) * a + green(bg) * (1 - a));
        int b = (int) Math.round(blue(fg) * a + blue(bg) * (1 - a));
        return rgb(r, g, b);
    }

    // -------------------------------------------------------------- OKLab

    static double cbrt(double v) {
        return v < 0 ? -Math.cbrt(-v) : Math.cbrt(v);
    }

    /** 线性光 → OKLab {L, a, b} */
    static double[] linearToOklab(double r, double g, double b) {
        double l = 0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b;
        double m = 0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b;
        double s = 0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b;
        double l_ = cbrt(l);
        double m_ = cbrt(m);
        double s_ = cbrt(s);
        return new double[]{
                0.2104542553 * l_ + 0.7936177850 * m_ - 0.0040720468 * s_,
                1.9779984951 * l_ - 2.4285922050 * m_ + 0.4505937099 * s_,
                0.0259040371 * l_ + 0.7827717662 * m_ - 0.8086757660 * s_
        };
    }

    /** OKLab → 线性光（可能越界，调用方自行判定） */
    static double[] oklabToLinear(double light, double a, double b) {
        double l_ = light + 0.3963377774 * a + 0.2158037573 * b;
        double m_ = light - 0.1055613458 * a - 0.0638541728 * b;
        double s_ = light - 0.0894841775 * a - 1.2914855480 * b;
        double l = l_ * l_ * l_;
        double m = m_ * m_ * m_;
        double s = s_ * s_ * s_;
        return new double[]{
                4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
                -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
                -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
        };
    }

    static boolean inGamut(double[] linear) {
        for (double v : linear) {
            if (v < -GAMUT_EPS || v > 1 + GAMUT_EPS) {
                return false;
            }
        }
        return true;
    }

    /** 任意颜色 → OKLCH {L(0..1), C, H(度)} */
    static double[] oklchOf(int color) {
        double[] lab = linearToOklab(
                toLinear(red(color)), toLinear(green(color)), toLinear(blue(color)));
        double c = Math.hypot(lab[1], lab[2]);
        double h = Math.toDegrees(Math.atan2(lab[2], lab[1]));
        if (h < 0) {
            h += 360;
        }
        return new double[]{lab[0], c, h};
    }

    // --------------------------------------------------------- tone 生成

    /** 相对亮度 Y（0..1）→ CIE L*（tone，0..100） */
    static double yToLstar(double y) {
        double d = 6.0 / 29.0;
        double fy = y > d * d * d ? Math.cbrt(y) : y / (3 * d * d) + 4.0 / 29.0;
        return 116 * fy - 16;
    }

    /** 颜色实际落在哪个 tone（按亮度反推，用于给 OEM 色调盘量坐标） */
    static double lstar(int color) {
        return clamp(yToLstar(relativeLuminance(color)), 0, 100);
    }

    /** CIE L*（0..100）→ 相对亮度 Y（0..1） */
    static double lstarToY(double lstar) {
        double fy = (clamp(lstar, 0, 100) + 16.0) / 116.0;
        double d = 6.0 / 29.0;
        return fy > d ? fy * fy * fy : 3 * d * d * (fy - 4.0 / 29.0);
    }

    /**
     * 生成一个 tone。
     *
     * @param lstar  CIE L*，0..100
     * @param chroma 目标 OKLCH 彩度（0..~0.37），越界时按色域二分收敛
     * @param hue    色相角（度）
     */
    static int tone(double lstar, double chroma, double hue) {
        return tone(lstar, chroma, hue, 1.0);
    }

    static int tone(double lstar, double chroma, double hue, double alpha01) {
        // 灰轴的 OKLab 明度 = Y^(1/3)，这样 tone 档位与 Material 的 L* 刻度一致
        double light = cbrt(lstarToY(lstar));
        double c = Math.max(0, chroma);
        double rad = Math.toRadians(hue);
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);

        double[] linear = oklabToLinear(light, c * cos, c * sin);
        if (!inGamut(linear)) {
            double lo = 0;
            double hi = c;
            for (int i = 0; i < 26; i++) {
                double mid = (lo + hi) / 2;
                if (inGamut(oklabToLinear(light, mid * cos, mid * sin))) {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            linear = oklabToLinear(light, lo * cos, lo * sin);
        }
        return withAlpha(rgb(toSrgb(linear[0]), toSrgb(linear[1]), toSrgb(linear[2])), alpha01);
    }

    /** OKLab 空间线性插值（比 sRGB 插值更接近观感，用于补齐系统没给的 tone 档） */
    static int lerp(int from, int to, double t) {
        double f = clamp(t, 0, 1);
        if (f <= 0) {
            return from;
        }
        if (f >= 1) {
            return to;
        }
        double[] a = linearToOklab(
                toLinear(red(from)), toLinear(green(from)), toLinear(blue(from)));
        double[] b = linearToOklab(
                toLinear(red(to)), toLinear(green(to)), toLinear(blue(to)));
        double[] linear = oklabToLinear(
                a[0] + (b[0] - a[0]) * f,
                a[1] + (b[1] - a[1]) * f,
                a[2] + (b[2] - a[2]) * f);
        return withAlpha(rgb(toSrgb(linear[0]), toSrgb(linear[1]), toSrgb(linear[2])), 1.0);
    }

    // --------------------------------------------------------- 对比度工具

    static double relativeLuminance(int color) {
        return 0.2126 * toLinear(red(color))
                + 0.7152 * toLinear(green(color))
                + 0.0722 * toLinear(blue(color));
    }

    /** WCAG 2.1 对比度，1..21 */
    static double contrast(int c1, int c2) {
        double a = relativeLuminance(c1);
        double b = relativeLuminance(c2);
        double hi = Math.max(a, b);
        double lo = Math.min(a, b);
        return (hi + 0.05) / (lo + 0.05);
    }

    /** 在两个候选色里挑与背景对比度更高的那个（文字色兜底用） */
    static int bestOn(int background, int candidateA, int candidateB) {
        return contrast(background, candidateA) >= contrast(background, candidateB)
                ? candidateA : candidateB;
    }

    static String hex(int color) {
        return String.format("#%06X", color & 0xFFFFFF);
    }
}

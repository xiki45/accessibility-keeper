package com.accessibilitymanager;

/**
 * 莫奈（Material You / Monet）配色引擎 —— 纯计算部分，不 import 任何 android 类。
 *
 * <p>两级结构：
 * <ol>
 *   <li>{@link Palettes}：六条色调盘（accent1/2/3、neutral1/2、error），每条 13 档。
 *       Android 12+ 直接读系统现成的 {@code android.R.color.system_*}；更低版本由
 *       {@link Palettes#fromSeed(int)} 现场生成。</li>
 *   <li>{@link Scheme}：把色调盘按 Material 3 的角色表映射成一套语义色
 *       （primary / 容器 / surface 各层 / outline…），明暗各一套；缺的档位在 OKLab 里插值补齐。</li>
 * </ol>
 *
 * <p><b>实机适配</b>：AOSP Android 12+ 的资源命名按传统色阶定义，{@code system_*_0} 是最亮（tone 100）、
 * {@code _1000} 是最暗（tone 0），与 Material 3 的 tone（0 黑 → 100 白）方向相反，且不同 ROM
 * 各档明度间距也有差异。因此这里做了两件事：按亮度归一成「暗 → 亮」，并用每档实测 L* 当插值坐标，
 * 不假定档位编号。</p>
 */
final class MonetEngine {

    /** 生成色调盘时用的 13 个档位（tone = TONE_STEPS[i] / 10.0，与 M3 升序 0..100 对齐，亮端保留 95/99 精细档） */
    static final int[] TONE_STEPS = {0, 100, 200, 300, 400, 500, 600, 700, 800, 900, 950, 990, 1000};

    private MonetEngine() {
    }

    // ------------------------------------------------------------- 色调盘

    /** 一条色调盘：13 个颜色 + 它们各自实测的 tone 坐标（升序）。 */
    static final class Ramp {

        final int[] colors;
        final double[] stops;

        Ramp(int[] tones) {
            this.colors = ascending(tones);
            this.stops = stopsOf(this.colors);
        }

        /** 按 tone 取色；落在两档之间时在 OKLab 里插值，观感更匀。 */
        int at(double tone) {
            double t = ColorMath.clamp(tone, 0, 100);
            if (t <= stops[0]) {
                return colors[0];
            }
            if (t >= stops[stops.length - 1]) {
                return colors[colors.length - 1];
            }
            for (int i = 0; i < stops.length - 1; i++) {
                if (t <= stops[i + 1]) {
                    double span = stops[i + 1] - stops[i];
                    double f = span <= 0 ? 0 : (t - stops[i]) / span;
                    return ColorMath.lerp(colors[i], colors[i + 1], f);
                }
            }
            return colors[colors.length - 1];
        }

        /**
         * 归一化成「暗 → 亮」。AOSP 资源按传统色阶定义（{@code _0} 为白、{@code _1000} 为黑），
         * 与 tone（0 黑 → 100 白）相反；不归一的话浅色主题的 surface（tone 98）会取到纯黑。
         */
        private static int[] ascending(int[] tones) {
            if (tones == null || tones.length < 2) {
                return tones == null ? new int[]{0xFF000000} : tones;
            }
            double first = ColorMath.relativeLuminance(tones[0]);
            double last = ColorMath.relativeLuminance(tones[tones.length - 1]);
            if (first <= last) {
                return tones;
            }
            int[] reversed = new int[tones.length];
            for (int i = 0; i < tones.length; i++) {
                reversed[i] = tones[tones.length - 1 - i];
            }
            return reversed;
        }

        private static double[] stopsOf(int[] colors) {
            double[] out = new double[colors.length];
            for (int i = 0; i < colors.length; i++) {
                out[i] = ColorMath.lstar(colors[i]);
            }
            for (int i = 1; i < out.length; i++) {
                if (out[i] <= out[i - 1]) {
                    out[i] = Math.min(100, out[i - 1] + 0.01);
                }
            }
            return out;
        }
    }

    /** 六条色调盘；{@link #hue} 是主色相（OKLCH H），用于把状态色/头像色拉回主题。 */
    static final class Palettes {

        final Ramp accent1;
        final Ramp accent2;
        final Ramp accent3;
        final Ramp neutral1;
        final Ramp neutral2;
        final Ramp error;
        final double hue;

        Palettes(int[] accent1, int[] accent2, int[] accent3,
                 int[] neutral1, int[] neutral2, int[] error) {
            this.accent1 = new Ramp(accent1);
            this.accent2 = new Ramp(accent2);
            this.accent3 = new Ramp(accent3);
            this.neutral1 = new Ramp(neutral1);
            this.neutral2 = new Ramp(neutral2);
            this.error = new Ramp(error);
            this.hue = ColorMath.oklchOf(this.accent1.at(40))[2];
        }

        int a1(double tone) {
            return accent1.at(tone);
        }

        int a2(double tone) {
            return accent2.at(tone);
        }

        int a3(double tone) {
            return accent3.at(tone);
        }

        int n1(double tone) {
            return neutral1.at(tone);
        }

        int n2(double tone) {
            return neutral2.at(tone);
        }

        int err(double tone) {
            return error.at(tone);
        }

        // ------------------------------------------------------- 现场生成

        /**
         * 由种子色生成六条色调盘。
         *
         * <p>彩度把 Material 的 HCT chroma 换算成 OKLCH 量级（HCT 36 ≈ OKLCH 0.145），
         * 色相沿用种子；tertiary 偏移 +60°，neutral 几乎去色，error 固定 29.5° 红。</p>
         */
        static Palettes fromSeed(int seed) {
            double[] lch = ColorMath.oklchOf(seed);
            double hue = lch[2];
            if (lch[1] < 0.012) {
                // 灰/黑白种子取不到色相：退回中性蓝，避免整屏纯灰
                hue = 218;
            }
            return new Palettes(
                    generate(hue, 0.145),
                    generate(hue + 12, 0.062),
                    generate(hue + 60, 0.095),
                    generate(hue, 0.010),
                    generate(hue, 0.024),
                    defaultError());
        }

        /** 标准错误色调盘（Android 12/13 尚无 system_error_* 时用作兜底） */
        static int[] defaultError() {
            return generate(29.5, 0.150);
        }

        private static int[] generate(double hue, double chroma) {
            int[] out = new int[TONE_STEPS.length];
            for (int i = 0; i < TONE_STEPS.length; i++) {
                double tone = TONE_STEPS[i] / 10.0;
                out[i] = ColorMath.tone(tone, chroma * taper(tone), hue);
            }
            return out;
        }

        /**
         * 高亮档位的彩度衰减：tone ≥ 85 之后同样的彩度在浅底上会显荧光
         * （浅色主题的 primaryContainer 就是 tone 90）。
         */
        private static double taper(double tone) {
            if (tone <= 85) {
                return 1.0;
            }
            double over = Math.min(15.0, tone - 85.0) / 15.0;
            return 1.0 - 0.72 * over;
        }
    }

    // --------------------------------------------------------------- 配色

    /** 一套完整的 Material 3 语义色（明或暗）。 */
    static final class Scheme {

        final boolean dark;
        final int seed;
        final double seedHue;

        final int primary, onPrimary, primaryContainer, onPrimaryContainer;
        final int secondary, onSecondary, secondaryContainer, onSecondaryContainer;
        final int tertiary, onTertiary, tertiaryContainer, onTertiaryContainer;
        final int error, onError, errorContainer, onErrorContainer;

        final int surface, surfaceDim, surfaceBright;
        final int containerLowest, containerLow, container, containerHigh, containerHighest;
        final int onSurface, surfaceVariant, onSurfaceVariant, outline, outlineVariant;
        final int inverseSurface, inverseOnSurface, inversePrimary, scrim;

        /** 状态语义色：正常 / 提醒 / 故障（色相被主色轻拉，避免与主题撞色） */
        final int stateOk, stateWarn, stateErr;

        private final Palettes p;

        private Scheme(Palettes p, boolean dark) {
            this.p = p;
            this.dark = dark;
            this.seed = p.a1(50);
            this.seedHue = p.hue;

            this.primary = p.a1(dark ? 80 : 40);
            this.onPrimary = p.a1(dark ? 20 : 100);
            this.primaryContainer = p.a1(dark ? 30 : 90);
            this.onPrimaryContainer = p.a1(dark ? 90 : 10);

            this.secondary = p.a2(dark ? 80 : 40);
            this.onSecondary = p.a2(dark ? 20 : 100);
            this.secondaryContainer = p.a2(dark ? 30 : 90);
            this.onSecondaryContainer = p.a2(dark ? 90 : 10);

            this.tertiary = p.a3(dark ? 80 : 40);
            this.onTertiary = p.a3(dark ? 20 : 100);
            this.tertiaryContainer = p.a3(dark ? 30 : 90);
            this.onTertiaryContainer = p.a3(dark ? 90 : 10);

            this.error = p.err(dark ? 80 : 40);
            this.onError = p.err(dark ? 20 : 100);
            this.errorContainer = p.err(dark ? 30 : 90);
            this.onErrorContainer = p.err(dark ? 90 : 10);

            this.surface = p.n1(dark ? 6 : 98);
            this.surfaceDim = p.n1(dark ? 6 : 87);
            this.surfaceBright = p.n1(dark ? 24 : 98);
            this.containerLowest = p.n1(dark ? 4 : 100);
            this.containerLow = p.n1(dark ? 10 : 96);
            this.container = p.n1(dark ? 12 : 94);
            this.containerHigh = p.n1(dark ? 17 : 92);
            this.containerHighest = p.n1(dark ? 22 : 90);
            this.onSurface = p.n1(dark ? 90 : 10);
            this.surfaceVariant = p.n2(dark ? 30 : 90);
            this.onSurfaceVariant = p.n2(dark ? 80 : 30);
            this.outline = p.n2(dark ? 60 : 50);
            this.outlineVariant = p.n2(dark ? 30 : 80);
            this.inverseSurface = p.n1(dark ? 90 : 20);
            this.inverseOnSurface = p.n1(dark ? 20 : 95);
            this.inversePrimary = p.a1(dark ? 40 : 80);
            this.scrim = p.n1(0);

            this.stateOk = harmonize(p, 145, 0.13, dark ? 78 : 40, 0.82);
            this.stateWarn = harmonize(p, 84, 0.145, dark ? 82 : 38, 0.82);
            this.stateErr = error;
        }

        static Scheme of(Palettes palettes, boolean dark) {
            return new Scheme(palettes, dark);
        }

        /** 把语义色色相向种子色相轻拉（偏移钳在 ±15° 内，融入主题的同时避免撞色） */
        private static int harmonize(Palettes p, double hue, double chroma, double tone, double keep) {
            double delta = ((p.hue - hue + 540) % 360) - 180;
            double shift = ColorMath.clamp(delta * (1.0 - keep), -15.0, 15.0);
            double mixed = (hue + shift + 360) % 360;
            return ColorMath.tone(tone, chroma, mixed);
        }

        /** 列表头像底色：由包名散列出一个被主色轻拉的浅色块 */
        int avatar(int hash, boolean darkTheme) {
            return ColorMath.tone(darkTheme ? 30 : 88, 0.045, avatarHue(hash));
        }

        /** 与头像底色成对的前景色 */
        int avatarText(int hash, boolean darkTheme) {
            return ColorMath.tone(darkTheme ? 88 : 32, 0.06, avatarHue(hash));
        }

        private double avatarHue(int hash) {
            double spread = ((long) (hash & 0x7FFFFFFF) * 37L) % 360L;
            double delta = spread - 180.0;
            return (p.hue + delta * 0.45 + 360) % 360;
        }

        /** 按状态挑语义色 */
        int stateColor(int state) {
            if (state == Health.NOT_RUNNING || state == Health.SUSPENDED
                    || state == Health.SUPPRESSED) {
                return stateWarn;
            }
            if (state == Health.GONE_COMPONENT || state == Health.GONE_UNINSTALLED) {
                return stateErr;
            }
            return stateOk;
        }

        /** 状态色的半透明底（用于色条底、徽标底） */
        int stateContainer(int state, double alpha) {
            return ColorMath.withAlpha(stateColor(state), alpha);
        }

        /** 跟随背景自动选深浅文字，给「底色不确定」的地方兜底 */
        int on(int background) {
            return ColorMath.bestOn(background, onSurface, surface);
        }
    }
}

package com.accessibilitymanager;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import moe.shizuku.api.BinderContainer;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuProvider;

/**
 * 主界面（v1.1 重写）。
 *
 * <p>视觉：Material You 结构 —— 顶部标题 + 莫奈渐变 Hero（守护状态 + 进度环）、
 * 运行环境卡、待处理卡（按状态色）、保活目标列表（头像 + 开关）、激活权限、行为设置、
 * 底部常驻主操作条。配色全部来自 {@link Monet}：Android 12+ 读系统色调盘（与系统
 * 动态取色完全一致），更低版本从壁纸提取种子色，也可手选固定色板；明暗两套各一份。</p>
 *
 * <p>功能与旧版完全一致：状态诊断仍由 {@link Health} 判定、动作仍由 {@link KeepAlive} 执行，
 * 这里只负责把结果画出来 + 转发点击。</p>
 */
public class MainActivity extends Activity {

    private static final int REQ_NOTIF = 1;
    private static final int REQ_SHIZUKU = 2;
    private static final String PERM = "android.permission.WRITE_SECURE_SETTINGS";
    private static final int MODE_AUTO = 0;      // Shizuku 优先，root 兜底
    private static final int MODE_SHIZUKU = 1;   // 只走 Shizuku
    private static final int MODE_ROOT = 2;      // 只走 root

    private Prefs prefs;
    private MonetEngine.Scheme s;
    private Ui ui;
    private boolean dark;

    // 结构
    private FrameLayout windowRoot;
    private ScrollView scroll;
    private LinearLayout content;
    private LinearLayout actionBar;

    // Hero
    private RingView ring;
    private TextView heroTitle;
    private TextView heroSub;
    private TextView heroBadge;

    // 运行环境
    private LinearLayout envCard;
    private View permDot;
    private View shzDot;
    private View svcDot;
    private View healthDot;
    private TextView permValue;
    private TextView shzValue;
    private TextView svcValue;
    private TextView healthValue;
    private TextView healthHint;

    // 待处理
    private LinearLayout problemBox;
    private TextView problemTitle;

    // 目标列表
    private LinearLayout listBox;
    private TextView countLabel;

    // 操作
    private Button shizukuBtn;
    private Button rootBtn;
    private Button revokeBtn;
    private Button actionBtn;
    private TextView themeChip;
    private Dialog appearanceSheet;
    /** 系统栏底部 inset：抽屉要垫在导航栏之上 */
    private int insetBottom;

    private final List<A11y.Item> items = new ArrayList<>();
    private final List<CompoundButton> boxes = new ArrayList<>();
    /** 诊断要走 PackageManager / SettingsProvider / 无障碍服务枚举，全部是 IPC，不能放主线程 */
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /** 合并重复刷新请求：刷新进行中再收到请求则记为 pendingRefresh，回来后补刷一次 */
    private volatile boolean refreshing;
    private volatile boolean pendingRefresh;
    /** 未启动保活时保留用户的本地勾选草稿，避免 onResume / Shizuku 回调冲掉勾选 */
    private Set<String> draftSelectedCanon;

    private final Shizuku.OnRequestPermissionResultListener shizukuPermissionListener =
            new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (requestCode != REQ_SHIZUKU) {
                        return;
                    }
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        grantViaShizuku();
                    } else {
                        toast("Shizuku 授权被拒绝");
                    }
                }
            };

    private final Shizuku.OnBinderReceivedListener binderListener =
            new Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            refreshAsync();
                        }
                    });
                }
            };

    // =========================================================== 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        dark = Monet.isDark(this);
        s = Monet.scheme(this, dark);
        ui = new Ui(this, s);
        // 先把内容装上：PhoneWindow.getInsetsController() 在 decor 还没建时会 NPE（Android 16 实测）
        setContentView(buildUi());
        setupWindow();
        requestNotifPermissionIfNeeded();
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener);
            Shizuku.addBinderReceivedListenerSticky(binderListener);
            ShizukuProvider.requestBinderForNonProviderProcess(this);
            tryFetchBinderFromProvider();
        } catch (Throwable ignored) {
        }
    }

    /** 边到边 + 系统栏图标反色；Android 15 起 targetSdk 35 强制边到边，必须自己处理 insets */
    private void setupWindow() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                window.setNavigationBarContrastEnforced(false);
            }
            WindowInsetsController controller = null;
            try {
                controller = window.getInsetsController();
            } catch (Throwable ignored) {
                // 极端情况下 decor 还没建好：系统栏图标就用主题默认值，不影响功能
            }
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : mask, mask);
            }
        } else {
            window.setStatusBarColor(s.surface);
            window.setNavigationBarColor(s.surface);
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            window.getDecorView().setSystemUiVisibility(dark ? 0 : flags);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 打开界面时顺手做一次静默诊断：清掉已卸载的目标、补回被关掉的。
        // 诊断本身是纯 IPC + 可能写系统设置，放后台线程，避免 ANR。
        if (prefs != null && prefs.enabled() && A11y.canWrite(this)) {
            try {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        KeepAlive.check(MainActivity.this.getApplicationContext(), false);
                    }
                });
            } catch (Throwable ignored) {
                // Activity 正在销毁时线程池可能已关闭，忽略即可
            }
        }
        refreshAsync();
        maybeStartService();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener);
            Shizuku.removeBinderReceivedListener(binderListener);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    // ============================================================ 界面构建

    private View buildUi() {
        windowRoot = new FrameLayout(this);
        windowRoot.setBackgroundColor(s.surface);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        windowRoot.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        content = ui.column();
        content.setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(24) + ui.dp(80));
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        content.addView(header());
        content.addView(hero(), ui.matchWrap(16));

        envCard = ui.card(cardFill());
        envCard.setPadding(0, ui.dp(4), 0, ui.dp(4));
        content.addView(envCard, ui.matchWrap(12));
        buildEnvironment();

        problemTitle = ui.section("需要处理");
        problemTitle.setPadding(ui.dp(4), ui.dp(22), 0, 0);
        problemTitle.setVisibility(View.GONE);
        content.addView(problemTitle, ui.matchWrap(0));

        problemBox = ui.column();
        problemBox.setVisibility(View.GONE);
        content.addView(problemBox, ui.matchWrap(8));

        LinearLayout listHead = ui.row();
        LinearLayout listTitles = ui.column();
        TextView listTitle = ui.section("保活目标");
        listTitle.setPadding(ui.dp(4), 0, 0, 0);
        listTitles.addView(listTitle);
        TextView listHint = ui.text("勾选后由前台服务与 JobScheduler 双通道守护", 11.5f,
                s.onSurfaceVariant);
        listHint.setPadding(ui.dp(4), ui.dp(3), 0, 0);
        listTitles.addView(listHint);
        listHead.addView(listTitles, ui.weight(1f, 0));
        countLabel = ui.text("", 11.5f, s.primary, true);
        listHead.addView(countLabel);
        listHead.setPadding(0, ui.dp(24), 0, 0);
        content.addView(listHead);

        listBox = ui.card(cardFill());
        listBox.setPadding(0, ui.dp(4), 0, ui.dp(4));
        content.addView(listBox, ui.matchWrap(8));

        content.addView(sectionTitle("激活权限", "只需一次"), ui.matchWrap(24));
        content.addView(permissionButtons(), ui.matchWrap(10));
        TextView permHint = ui.text(
                "写设置权限（WRITE_SECURE_SETTINGS）不能用弹窗申请，只能由 Shizuku / root / 电脑 adb 授予；"
                        + "重装应用后才需要重新激活。", 11.5f, s.onSurfaceVariant);
        permHint.setLineSpacing(ui.dp(2), 1f);
        permHint.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), 0);
        content.addView(permHint);

        content.addView(sectionTitle("行为", ""), ui.matchWrap(24));
        content.addView(behaviorCard(), ui.matchWrap(8));

        TextView footer = ui.text("v" + appVersion() + " · 纯 framework 实现 · 无第三方依赖 · 不联网",
                10.5f, ui.alpha(s.onSurfaceVariant, 0.8));
        footer.setPadding(ui.dp(4), ui.dp(22), 0, 0);
        content.addView(footer);

        buildActionBar();

        if (Build.VERSION.SDK_INT >= 30) {
            windowRoot.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    applyInsets(bars.top, bars.bottom);
                    return insets;
                }
            });
        }
        return windowRoot;
    }

    private void applyInsets(int top, int bottom) {
        insetBottom = bottom;
        content.setPadding(ui.dp(20), ui.dp(14) + top, ui.dp(20), ui.dp(24) + ui.dp(80) + bottom);
        actionBar.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10) + bottom);
    }

    // ---------------------------------------------------------------- 头部

    private View header() {
        LinearLayout row = ui.row();

        LinearLayout titles = ui.column();
        TextView title = ui.text("Accessibility Keeper", 23f, s.onSurface, true);
        titles.addView(title);
        TextView sub = ui.text("无障碍保活 · 被系统关掉后自动恢复", 11.5f, s.onSurfaceVariant);
        sub.setPadding(0, ui.dp(4), 0, 0);
        titles.addView(sub);
        row.addView(titles, ui.weight(1f, 0));

        themeChip = pill("配色", s.containerHigh, s.onSurface, 0);
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(32));
        chipLp.leftMargin = ui.dp(8);
        row.addView(themeChip, chipLp);
        themeChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAppearanceSheet();
            }
        });
        // 按钮上带一颗当前种子色的点：不看文字也知道现在是什么配色
        GradientDrawable seedDot = ui.oval(Monet.seed(this));
        seedDot.setBounds(0, 0, ui.dp(9), ui.dp(9));
        themeChip.setCompoundDrawables(seedDot, null, null, null);
        themeChip.setCompoundDrawablePadding(ui.dp(7));
        return row;
    }

    // ---------------------------------------------------------------- Hero

    private View hero() {
        LinearLayout hero = ui.row();
        int fill = s.primaryContainer;
        int end = ColorMath.lerp(s.primaryContainer, s.surface, dark ? 0.16 : 0.28);
        hero.setBackground(ui.tap(ui.gradient(fill, end, 26f), 26f,
                ui.alpha(s.onPrimaryContainer, 0.10)));
        hero.setPadding(ui.dp(20), ui.dp(18), ui.dp(18), ui.dp(18));

        LinearLayout left = ui.column();
        heroBadge = ui.chip("守护状态", ui.alpha(s.onPrimaryContainer, 0.12),
                ui.alpha(s.onPrimaryContainer, 0.85));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        left.addView(heroBadge, badgeLp);

        heroTitle = ui.text("—", 25f, s.onPrimaryContainer, true);
        heroTitle.setPadding(0, ui.dp(10), 0, 0);
        left.addView(heroTitle);

        heroSub = ui.text("", 11.5f, ui.alpha(s.onPrimaryContainer, 0.78));
        heroSub.setLineSpacing(ui.dp(2), 1f);
        heroSub.setPadding(0, ui.dp(6), ui.dp(6), 0);
        left.addView(heroSub);
        hero.addView(left, ui.weight(1f, 0));

        ring = new RingView(this);
        ring.setColors(ui.alpha(s.primary, 0.16), s.primary, s.onPrimaryContainer,
                ui.alpha(s.onPrimaryContainer, 0.7));
        ring.setData("—", "正常", 0f, false);
        LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(ui.dp(88), ui.dp(88));
        ringLp.leftMargin = ui.dp(10);
        hero.addView(ring, ringLp);
        return hero;
    }

    // ------------------------------------------------------------ 运行环境

    private void buildEnvironment() {
        LinearLayout perm = statusRow("写设置权限");
        permDot = (View) perm.getTag();
        permValue = (TextView) perm.getChildAt(2);
        envCard.addView(perm);
        envCard.addView(divider(0, 0));

        LinearLayout shz = statusRow("Shizuku");
        shzDot = (View) shz.getTag();
        shzValue = (TextView) shz.getChildAt(2);
        envCard.addView(shz);
        envCard.addView(divider(0, 0));

        LinearLayout svc = statusRow("保活服务");
        svcDot = (View) svc.getTag();
        svcValue = (TextView) svc.getChildAt(2);
        envCard.addView(svc);
        envCard.addView(divider(0, 0));

        LinearLayout health = statusRow("目标状态");
        healthDot = (View) health.getTag();
        healthValue = (TextView) health.getChildAt(2);
        envCard.addView(health);

        healthHint = ui.text("", 11.5f, s.stateWarn);
        healthHint.setLineSpacing(ui.dp(2), 1f);
        healthHint.setPadding(ui.dp(34), 0, ui.dp(16), ui.dp(12));
        healthHint.setVisibility(View.GONE);
        envCard.addView(healthHint);
    }

    /** 一行「圆点 + 名称 + 值」，tag 里挂圆点方便后面改色 */
    private LinearLayout statusRow(String name) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(16), ui.dp(11), ui.dp(16), ui.dp(11));

        View dot = ui.dot(8, s.outline);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(ui.dp(8), ui.dp(8));
        row.addView(dot, dotLp);

        TextView label = ui.text(name, 13.5f, s.onSurfaceVariant);
        LinearLayout.LayoutParams nameLp = ui.weight(1f, 0);
        nameLp.leftMargin = ui.dp(12);
        row.addView(label, nameLp);

        TextView value = ui.text("—", 13.5f, s.onSurface, true);
        row.addView(value);
        row.setTag(dot);
        return row;
    }

    private void setStatus(View dot, TextView value, String text, int color) {
        if (value != null) {
            value.setText(text);
            value.setTextColor(color);
        }
        if (dot != null) {
            dot.setBackground(ui.oval(color));
        }
    }

    // ------------------------------------------------------------- 待处理

    private void refreshProblems(Health.Report rep) {
        if (problemBox == null) {
            return;
        }
        problemBox.removeAllViews();
        if (rep == null || !prefs.enabled()) {
            problemBox.setVisibility(View.GONE);
            if (problemTitle != null) {
                problemTitle.setVisibility(View.GONE);
            }
            return;
        }
        int shown = 0;
        for (Health.Entry e : rep.entries) {
            if (e.state != Health.NOT_RUNNING && e.state != Health.SUSPENDED
                    && e.state != Health.SUPPRESSED && e.state != Health.GONE_COMPONENT) {
                continue;
            }
            problemBox.addView(problemRow(e), ui.matchWrap(shown == 0 ? 0 : 8));
            shown++;
        }
        problemBox.setVisibility(shown > 0 ? View.VISIBLE : View.GONE);
        if (problemTitle != null) {
            problemTitle.setText(shown > 0 ? "需要处理 · " + shown : "需要处理");
            problemTitle.setVisibility(shown > 0 ? View.VISIBLE : View.GONE);
        }
    }

    private View problemRow(final Health.Entry e) {
        int accent = s.stateColor(e.state);

        LinearLayout card = ui.row();
        card.setPadding(0, 0, 0, 0);
        card.setBackground(ui.round(cardAlt(), Ui.R_CARD));
        card.setElevation(ui.dp(1));

        View bar = new View(this);
        bar.setBackground(ui.round(accent, 2f));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ui.dp(4), ViewGroup.LayoutParams.MATCH_PARENT);
        barLp.setMargins(ui.dp(6), ui.dp(10), 0, ui.dp(10));
        card.addView(bar, barLp);

        LinearLayout body = ui.column();
        body.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        card.addView(body, ui.weight(1f, 0));

        LinearLayout head = ui.row();
        String name = e.label == null || e.label.isEmpty() ? e.pkg : e.label;
        head.addView(ui.text(name, 14f, s.onSurface, true), ui.weight(1f, 0));
        head.addView(ui.chip(stateName(e.state), ui.alpha(accent, 0.14), accent));
        body.addView(head);

        String why;
        if (e.state == Health.NOT_RUNNING) {
            why = "无障碍绑定已失效（进程被杀后 framework 会标记 crashed，不会自行重 Bind）："
                    + "保活会自动重置一次绑定；仍失败就打开一次该应用，并检查省电「无限制」/自启动";
        } else {
            why = TextUtils.isEmpty(e.detail) ? "该服务当前不可用" : e.detail;
        }
        TextView whyView = ui.text(why, 11.5f, s.onSurfaceVariant);
        whyView.setLineSpacing(ui.dp(2), 1f);
        whyView.setPadding(0, ui.dp(6), 0, ui.dp(10));
        body.addView(whyView);

        LinearLayout buttons = ui.row();
        boolean canOpen = e.state != Health.GONE_COMPONENT
                && e.state != Health.SUPPRESSED
                && launchIntentOf(e.pkg) != null;
        if (canOpen) {
            Button open = smallButton("打开该应用", s.secondaryContainer,
                    s.onSecondaryContainer, 0);
            open.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    launchTarget(e.pkg);
                }
            });
            buttons.addView(open, ui.weight(1f, 0));
        }
        Button remove = smallButton("从保活列表移除", Color.TRANSPARENT, s.error,
                ui.alpha(s.error, 0.35));
        remove.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                removeTarget(e.key);
            }
        });
        LinearLayout.LayoutParams removeLp = ui.weight(1f, 0);
        if (canOpen) {
            removeLp.leftMargin = ui.dp(8);
        }
        buttons.addView(remove, removeLp);
        body.addView(buttons);
        return card;
    }

    private String stateName(int state) {
        if (state == Health.NOT_RUNNING) {
            return "未运行";
        }
        if (state == Health.SUSPENDED) {
            return "已停用";
        }
        if (state == Health.SUPPRESSED) {
            return "受抑制";
        }
        if (state == Health.GONE_COMPONENT) {
            return "服务失效";
        }
        if (state == Health.GONE_UNINSTALLED) {
            return "已卸载";
        }
        if (state == Health.NEED_WRITE) {
            return "待恢复";
        }
        return "正常";
    }

    // ------------------------------------------------------------- 目标列表

    /**
     * 渲染无障碍服务列表。
     *
     * 数据（包枚举 + 应用名）已经在后台线程取好，这里只做 UI 构建：
     * 每次 onResume 对四十来个服务逐个 loadLabel 是实打实的 IPC，放主线程就是 ANR 隐患。
     */
    private void renderServices(List<A11y.Item> loaded, String daemon) {
        listBox.removeAllViews();
        items.clear();
        boxes.clear();

        items.addAll(loaded);
        final boolean enabled = prefs != null && prefs.enabled();
        Set<String> selectedCanon = new LinkedHashSet<>();
        if (!enabled && draftSelectedCanon != null) {
            selectedCanon.addAll(draftSelectedCanon);
        } else {
            for (String id : A11y.split(daemon)) {
                selectedCanon.add(Health.canon(id));
            }
        }

        if (countLabel != null) {
            countLabel.setText(items.isEmpty() ? "" : selectedCanon.size() + " / " + items.size());
        }

        if (items.isEmpty()) {
            TextView empty = ui.text("设备上还没有安装任何无障碍服务", 12.5f, s.onSurfaceVariant);
            empty.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
            listBox.addView(empty);
            return;
        }

        for (int i = 0; i < items.size(); i++) {
            final A11y.Item item = items.get(i);
            final Switch sw = new Switch(this);
            styleSwitch(sw);
            sw.setChecked(selectedCanon.contains(Health.canon(item.id)));
            sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    onServiceCheckChanged();
                }
            });
            boxes.add(sw);

            LinearLayout row = ui.row();
            row.setPadding(ui.dp(14), ui.dp(9), ui.dp(12), ui.dp(9));

            int hash = item.pkg == null ? item.id.hashCode() : item.pkg.hashCode();
            TextView avatar = ui.text(initialOf(item.label), 15f, s.avatarText(hash, dark), true);
            avatar.setGravity(Gravity.CENTER);
            avatar.setBackground(ui.oval(s.avatar(hash, dark)));
            LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38));
            row.addView(avatar, avatarLp);

            LinearLayout texts = ui.column();
            LinearLayout.LayoutParams textLp = ui.weight(1f, 0);
            textLp.leftMargin = ui.dp(12);
            textLp.rightMargin = ui.dp(8);

            TextView name = ui.text(item.label, 13.5f, s.onSurface, true);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(name);
            TextView id = ui.text(item.id, 10.5f, s.onSurfaceVariant);
            id.setSingleLine(true);
            id.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            id.setPadding(0, ui.dp(3), 0, 0);
            texts.addView(id);
            row.addView(texts, textLp);

            row.addView(sw);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sw.toggle();
                }
            });

            listBox.addView(row);
            if (i < items.size() - 1) {
                listBox.addView(divider(ui.dp(64), ui.dp(14)));
            }
        }
    }

    private String initialOf(String label) {
        String text = label == null ? "" : label.trim();
        if (text.isEmpty()) {
            return "?";
        }
        return text.substring(0, 1).toUpperCase();
    }

    /** 勾选变化：未运行时保存本地草稿；运行中即时更新保活列表 */
    private void onServiceCheckChanged() {
        List<String> chosen = new ArrayList<>();
        Set<String> chosenCanon = new LinkedHashSet<>();
        for (int i = 0; i < boxes.size() && i < items.size(); i++) {
            if (boxes.get(i).isChecked()) {
                chosen.add(items.get(i).id);
                chosenCanon.add(Health.canon(items.get(i).id));
            }
        }
        if (countLabel != null) {
            countLabel.setText(items.isEmpty() ? "" : chosen.size() + " / " + items.size());
        }
        if (prefs == null || !prefs.enabled()) {
            draftSelectedCanon = chosenCanon;
            return;
        }
        if (chosen.isEmpty()) {
            toast("保活运行中至少保留一个服务；如需全部取消请点「停止保活」");
            refreshAsync();
            return;
        }
        prefs.setDaemon(A11y.join(chosen));
        KeepAlive.resetBackoff();
        KeepAlive.checkAsync(getApplicationContext(), false);
        refreshAsync();
    }

    // ------------------------------------------------------------- 权限按钮

    private View permissionButtons() {
        LinearLayout row = ui.row();
        shizukuBtn = smallButton("Shizuku 激活", s.primary, s.onPrimary, 0);
        shizukuBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activateByShizuku();
            }
        });
        row.addView(shizukuBtn, ui.weight(1f, 0));

        rootBtn = smallButton("root 激活", s.secondaryContainer, s.onSecondaryContainer, 0);
        rootBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                grantByRoot();
            }
        });
        LinearLayout.LayoutParams rootLp = ui.weight(1f, 0);
        rootLp.leftMargin = ui.dp(8);
        row.addView(rootBtn, rootLp);

        revokeBtn = smallButton("撤销", Color.TRANSPARENT, s.error, ui.alpha(s.error, 0.35));
        revokeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                revokePermission();
            }
        });
        LinearLayout.LayoutParams revokeLp = ui.weight(0.7f, 0);
        revokeLp.leftMargin = ui.dp(8);
        row.addView(revokeBtn, revokeLp);
        return row;
    }

    // ------------------------------------------------------------- 行为设置

    private View behaviorCard() {
        LinearLayout card = ui.card(cardFill());
        card.setPadding(0, ui.dp(2), 0, ui.dp(2));

        final Switch boot = new Switch(this);
        styleSwitch(boot);
        boot.setChecked(prefs.boot());
        boot.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setBoot(isChecked);
            }
        });
        card.addView(switchRow("开机自动启动", "开机 / 应用更新后自动拉起保活", boot));
        card.addView(divider(0, 0));

        final Switch toast = new Switch(this);
        styleSwitch(toast);
        toast.setChecked(prefs.toast());
        toast.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setToast(isChecked);
            }
        });
        card.addView(switchRow("恢复时提示", "同一状态只提示一次，避免刷屏", toast));
        card.addView(divider(0, 0));

        LinearLayout nav = ui.row();
        nav.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        LinearLayout navTexts = ui.column();
        navTexts.addView(ui.text("打开系统「自启动」设置", 13.5f, s.onSurface, true));
        TextView navSub = ui.text("MIUI / HyperOS 等需要在这里允许后台启动", 11f, s.onSurfaceVariant);
        navSub.setPadding(0, ui.dp(3), 0, 0);
        navTexts.addView(navSub);
        nav.addView(navTexts, ui.weight(1f, 0));
        TextView arrow = ui.text("›", 20f, s.onSurfaceVariant);
        nav.addView(arrow);
        nav.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAutoStartSettings();
            }
        });
        nav.setBackground(ui.tap(Color.TRANSPARENT, 0f, ui.alpha(s.onSurface, 0.08)));
        card.addView(nav);
        return card;
    }

    private View switchRow(String title, String sub, CompoundButton control) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(16), ui.dp(11), ui.dp(16), ui.dp(11));
        LinearLayout texts = ui.column();
        texts.addView(ui.text(title, 13.5f, s.onSurface, true));
        TextView subView = ui.text(sub, 11f, s.onSurfaceVariant);
        subView.setPadding(0, ui.dp(3), 0, 0);
        texts.addView(subView);
        row.addView(texts, ui.weight(1f, 0));
        row.addView(control);
        return row;
    }

    // ----------------------------------------------------------- 底部操作条

    private void buildActionBar() {
        actionBar = ui.column();
        actionBar.setBackgroundColor(s.containerLow);
        actionBar.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10));

        actionBar.addView(ui.hairline(ui.alpha(s.outlineVariant, 0.9)),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.dp(1))));

        actionBtn = new Button(this);
        actionBtn.setAllCaps(false);
        actionBtn.setTypeface(ui.medium());
        actionBtn.setTextSize(15f);
        actionBtn.setIncludeFontPadding(false);
        actionBtn.setMinHeight(0);
        actionBtn.setMinimumHeight(0);
        actionBtn.setMinWidth(0);
        actionBtn.setMinimumWidth(0);
        actionBtn.setStateListAnimator(null);
        actionBtn.setGravity(Gravity.CENTER);
        actionBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleService();
            }
        });
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(52));
        btnLp.topMargin = ui.dp(10);
        actionBar.addView(actionBtn, btnLp);

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.gravity = Gravity.BOTTOM;
        windowRoot.addView(actionBar, barLp);
        styleActionButton(false);
    }

    private void styleActionButton(boolean running) {
        if (actionBtn == null) {
            return;
        }
        if (running) {
            actionBtn.setText("停止保活");
            actionBtn.setTextColor(s.onSecondaryContainer);
            actionBtn.setBackground(ui.tap(s.secondaryContainer, 18f));
        } else {
            actionBtn.setText("开始保活");
            actionBtn.setTextColor(s.onPrimary);
            actionBtn.setBackground(ui.tap(s.primary, 18f));
        }
    }

    // ============================================================ 状态刷新

    private void refreshAsync() {
        if (refreshing) {
            pendingRefresh = true;
            return;
        }
        refreshing = true;
        pendingRefresh = false;
        final Context app = getApplicationContext();
        try {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    final boolean canWrite = A11y.canWrite(app);
                    boolean szAlive = false;
                    boolean szGranted = false;
                    try {
                        szAlive = Shizuku.pingBinder();
                        if (szAlive) {
                            szGranted = Shizuku.checkSelfPermission()
                                    == PackageManager.PERMISSION_GRANTED;
                        }
                    } catch (Throwable ignored) {
                    }
                    final String daemon = prefs.daemon();
                    final boolean enabled = prefs.enabled();
                    final boolean configured = enabled && !daemon.isEmpty() && canWrite;
                    final boolean running = DaemonService.isRunning();
                    Health.Report rep = null;
                    if (configured) {
                        try {
                            rep = Health.inspect(app, daemon);
                        } catch (Throwable ignored) {
                        }
                    }
                    final List<A11y.Item> loaded = A11y.listServices(app);
                    final boolean fCanWrite = canWrite;
                    final boolean fSzAlive = szAlive;
                    final boolean fSzGranted = szGranted;
                    final Health.Report fRep = rep;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            refreshing = false;
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            applyStatus(fCanWrite, fSzAlive, fSzGranted,
                                    enabled, configured, running, daemon);
                            renderServices(loaded, daemon);
                            updateHealth(fRep, configured);
                            refreshProblems(fRep);
                            if (pendingRefresh) {
                                pendingRefresh = false;
                                refreshAsync();
                            }
                        }
                    });
                }
            });
        } catch (Throwable t) {
            // 线程池已关闭（Activity 正在销毁）：不保留 refreshing 标志
            refreshing = false;
            pendingRefresh = false;
        }
    }

    /** 把后台取到的状态刷到界面（纯 UI，无 IPC） */
    private void applyStatus(boolean canWrite, boolean shizukuAlive, boolean shizukuGranted,
                             boolean enabled, boolean configured, boolean running, String daemon) {
        int targetCount = A11y.split(daemon).size();

        if (canWrite) {
            setStatus(permDot, permValue, "已授予", s.stateOk);
        } else {
            setStatus(permDot, permValue, "未授予", s.stateErr);
        }

        if (shizukuBtn != null) {
            shizukuBtn.setAlpha(canWrite ? 0.55f : 1f);
        }
        if (rootBtn != null) {
            rootBtn.setAlpha(canWrite ? 0.55f : 1f);
        }
        if (revokeBtn != null) {
            revokeBtn.setEnabled(canWrite);
            revokeBtn.setAlpha(canWrite ? 1f : 0.4f);
        }

        if (!shizukuAlive) {
            setStatus(shzDot, shzValue, "未运行", s.onSurfaceVariant);
        } else if (shizukuGranted) {
            setStatus(shzDot, shzValue, "已连接", s.stateOk);
        } else {
            setStatus(shzDot, shzValue, "等待授权", s.stateWarn);
        }

        if (running) {
            setStatus(svcDot, svcValue, "运行中 · " + targetCount, s.stateOk);
        } else if (configured) {
            // 配置在、服务没跑：以前这里会直接显示"运行中"，与事实相反
            setStatus(svcDot, svcValue, "等待拉起", s.stateWarn);
        } else {
            setStatus(svcDot, svcValue, "已停止", s.onSurfaceVariant);
        }

        // Hero 文案：一眼能看出当前到底在干什么
        if (heroTitle == null) {
            return;
        }
        if (!canWrite) {
            heroTitle.setText("未激活");
            heroSub.setText("缺少「写设置」权限。用下面的 Shizuku 或 root 激活一次即可。");
        } else if (!enabled) {
            heroTitle.setText("已停止");
            heroSub.setText("勾选需要守护的服务，然后点下方「开始保活」。");
        } else if (!running) {
            heroTitle.setText("正在拉起");
            heroSub.setText("配置已保存，前台服务启动中；JobScheduler 会在 15 分钟内兜底。");
        } else {
            heroTitle.setText("守护中");
            heroSub.setText(targetCount + " 个目标 · 每 30 秒巡检 · 掉线自动重绑");
        }

        styleActionButton(enabled);
    }

    /**
     * 目标健康度：这一栏就是"具体的问题消息"。
     *
     * 区分已卸载 / 服务失效 / 无障碍总开关关闭 / 已启用但没跑起来（自启动、省电拦截），
     * 比反复弹 toast 有用得多；同时驱动 Hero 的进度环。
     */
    private void updateHealth(Health.Report rep, boolean configured) {
        if (healthValue == null) {
            return;
        }
        if (!configured) {
            setStatus(healthDot, healthValue, "—", s.onSurfaceVariant);
            showHint(null);
            updateRing(null, false);
            return;
        }
        if (rep == null) {
            setStatus(healthDot, healthValue, "未知", s.onSurfaceVariant);
            showHint(null);
            updateRing(null, true);
            return;
        }
        String text;
        int color;
        String hint = null;
        if (rep.uninstalled > 0) {
            text = rep.uninstalled + " 个已卸载";
            color = s.stateErr;
            hint = rep.labels(Health.GONE_UNINSTALLED) + " 的应用已卸载，已自动移出保活列表";
        } else if (rep.goneComponent > 0) {
            text = rep.goneComponent + " 个服务失效";
            color = s.stateErr;
            hint = rep.labels(Health.GONE_COMPONENT)
                    + " 的无障碍服务已不存在或被禁用，可在下面点「从保活列表移除」";
        } else if (rep.suspended > 0) {
            text = rep.suspended + " 个已停用";
            color = s.stateWarn;
            hint = rep.labels(Health.SUSPENDED)
                    + " 处于停用状态（force-stop），打开一次该应用即可恢复";
        } else if (rep.suppressed > 0) {
            text = rep.suppressed + " 个受抑制";
            color = s.stateWarn;
            hint = rep.labels(Health.SUPPRESSED)
                    + " 同时掉线，疑似系统级抑制（自动化工具或框架重建），暂不重绑";
        } else if (!rep.a11yOn) {
            text = "无障碍已关闭";
            color = s.stateErr;
            hint = "系统无障碍总开关被关掉了，保活对象无法运行，请到系统设置里重新打开";
        } else if (rep.notRunning > 0) {
            text = rep.notRunning + " 个掉线";
            color = s.stateWarn;
            hint = rep.labels(Health.NOT_RUNNING)
                    + " 已在无障碍设置中启用，但系统没有重新 Bind（进程被杀后会被标记为 crashed）："
                    + "保活会自动重置一次绑定并重新拉起；仍失败就打开一次该应用，"
                    + "并检查省电「无限制」/自启动";
        } else if (rep.needWrite > 0) {
            text = rep.needWrite + " 个待恢复";
            color = s.stateWarn;
            hint = "下一轮巡检会自动写回；若写入后反复被系统撤回，会暂停 5 分钟并在通知里说明原因";
        } else {
            text = "全部正常 · " + rep.aliveCount;
            color = s.stateOk;
        }
        setStatus(healthDot, healthValue, text, color);
        showHint(hint);
        updateRing(rep, true);
    }

    private void updateRing(Health.Report rep, boolean configured) {
        if (ring == null) {
            return;
        }
        if (!configured || rep == null) {
            ring.setData("—", configured ? "未知" : "待启动", 0f, true);
            return;
        }
        int total = rep.entries.size();
        int ok = rep.ok;
        float fraction = total <= 0 ? 0f : (float) ok / total;
        String label = total <= 0 ? "—" : ok + "/" + total;
        String sub = ok == total ? "正常" : (ok == 0 ? "全部掉线" : "部分正常");
        ring.setData(label, sub, fraction, true);
    }

    private void showHint(String text) {
        if (healthHint == null) {
            return;
        }
        if (text == null || text.length() == 0) {
            healthHint.setVisibility(View.GONE);
            return;
        }
        healthHint.setText(text);
        healthHint.setVisibility(View.VISIBLE);
    }

    // =============================================================== 激活

    private void activateByShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                ShizukuProvider.requestBinderForNonProviderProcess(this);
                tryFetchBinderFromProvider();
                toast("正在连接 Shizuku…");
                new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (Shizuku.pingBinder()) {
                            activateByShizuku();
                        } else {
                            toast("Shizuku 未运行，请先在 Shizuku 里启动服务");
                        }
                    }
                }, 1200);
                return;
            }
            if (Shizuku.isPreV11()) {
                toast("Shizuku 版本过低，请升级");
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                grantViaShizuku();
                return;
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                toast("请在 Shizuku 中手动允许本应用");
                return;
            }
            Shizuku.requestPermission(REQ_SHIZUKU);
        } catch (Throwable t) {
            toast("Shizuku 调用失败：" + t.getClass().getSimpleName());
        }
    }

    /** 以特权身份执行一条 shell 命令：Shizuku 优先，失败回落 root。 */
    private void runPrivileged(final String cmd, final int mode, final Boolean expectCanWrite,
                               final String okMsg, final String errMsg,
                               final Runnable onSuccess) {
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                // 1) Shizuku
                if (mode != MODE_ROOT) {
                    moe.shizuku.server.IRemoteProcess p = null;
                    try {
                        if (Shizuku.pingBinder()
                                && Shizuku.checkSelfPermission()
                                == PackageManager.PERMISSION_GRANTED) {
                            moe.shizuku.server.IShizukuService service =
                                    moe.shizuku.server.IShizukuService.Stub
                                            .asInterface(Shizuku.getBinder());
                            p = service.newProcess(new String[]{"sh", "-c", cmd}, null, null);
                            ok = p.waitFor() == 0;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (p != null) {
                            try {
                                p.destroy();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
                // 2) root
                if (!ok && mode != MODE_SHIZUKU) {
                    Process p = null;
                    try {
                        p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                        ok = p.waitFor() == 0;
                    } catch (Throwable ignored) {
                    } finally {
                        if (p != null) {
                            try {
                                p.destroy();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
                if (ok && expectCanWrite != null) {
                    ok = A11y.canWrite(app) == expectCanWrite.booleanValue();
                }
                final boolean success = ok;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        refreshAsync();
                        toast(success ? okMsg : errMsg);
                        if (success && onSuccess != null) {
                            onSuccess.run();
                        }
                    }
                });
            }
        }).start();
    }

    private void grantViaShizuku() {
        toast("正在授予写设置权限…");
        runPrivileged("pm grant " + getPackageName() + " " + PERM, MODE_SHIZUKU, Boolean.TRUE,
                "激活成功", "Shizuku 激活失败",
                new Runnable() {
                    @Override
                    public void run() {
                        resumeAfterActivation();
                    }
                });
    }

    private void grantByRoot() {
        toast("正在请求 root 授权…");
        runPrivileged("pm grant " + getPackageName() + " " + PERM, MODE_ROOT, Boolean.TRUE,
                "激活成功", "root 激活失败，请改用 Shizuku 或电脑 adb",
                new Runnable() {
                    @Override
                    public void run() {
                        resumeAfterActivation();
                    }
                });
    }

    /** 重新激活后，如果之前选过服务，自动恢复保活 */
    private void resumeAfterActivation() {
        if (!prefs.daemon().isEmpty()) {
            prefs.setEnabled(true);
            KeepAlive.resetBackoff();
        }
        maybeStartService();
        refreshAsync();
    }

    /** 撤销写设置权限，并停掉保活（否则服务会一直写失败） */
    private void revokePermission() {
        toast("正在撤销写设置权限…");
        prefs.setEnabled(false);
        KeepAlive.cancelPendingNonHeal();
        try {
            stopService(new Intent(this, DaemonService.class));
            Scheduler.cancel(this);
        } catch (Throwable ignored) {
        }
        runPrivileged("pm revoke " + getPackageName() + " " + PERM, MODE_AUTO, Boolean.FALSE,
                "已撤销写设置权限", "撤销失败，请检查 Shizuku / root 是否可用", null);
    }

    private void tryFetchBinderFromProvider() {
        try {
            if (Shizuku.pingBinder()) {
                return;
            }
            Uri uri = Uri.parse("content://" + getPackageName() + ".shizuku");
            Bundle out = getContentResolver().call(uri, "getBinder", null, new Bundle());
            if (out == null) {
                return;
            }
            out.setClassLoader(BinderContainer.class.getClassLoader());
            BinderContainer c = out.getParcelable("moe.shizuku.privileged.api.intent.extra.BINDER");
            if (c != null && c.binder != null) {
                Shizuku.onBinderReceived(c.binder, getPackageName());
            }
        } catch (Throwable ignored) {
        }
    }

    private void openAutoStartSettings() {
        String[][] candidates = {
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.miui.securitycenter", "com.miui.permui.autostart.AutoStartManagementActivity"},
                {"com.miui.securitycenter", "com.miui.securitycenter.MainActivity"},
        };
        for (String[] c : candidates) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(c[0], c[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
            toast("请在「自启动 / 省电策略」中允许本应用");
        } catch (Throwable ignored) {
        }
    }

    // =============================================================== 保活

    private void maybeStartService() {
        if (!prefs.enabled() || prefs.daemon().isEmpty() || !A11y.canWrite(this)) {
            return;
        }
        try {
            startForegroundService(new Intent(this, DaemonService.class));
        } catch (Throwable ignored) {
        }
        Scheduler.schedule(this);
    }

    private void toggleService() {
        if (prefs.enabled()) {
            prefs.setEnabled(false);
            draftSelectedCanon = null;
            KeepAlive.cancelPendingNonHeal();
            stopService(new Intent(this, DaemonService.class));
            Scheduler.cancel(this);
            refreshAsync();
            toast("已停止保活");
            return;
        }

        List<String> chosen = new ArrayList<>();
        for (int i = 0; i < boxes.size(); i++) {
            if (boxes.get(i).isChecked() && i < items.size()) {
                chosen.add(items.get(i).id);
            }
        }
        if (chosen.isEmpty()) {
            toast("请先勾选至少一个无障碍服务");
            return;
        }
        if (!A11y.canWrite(this)) {
            toast("请先激活写设置权限");
            return;
        }

        prefs.setDaemon(A11y.join(chosen));
        prefs.setEnabled(true);
        draftSelectedCanon = null;
        KeepAlive.resetBackoff();
        startForegroundService(new Intent(this, DaemonService.class));
        Scheduler.schedule(this);
        refreshAsync();
        toast("已开始保活 " + chosen.size() + " 个服务");
    }

    private void requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    // ========================================================= 外观与取色

    /**
     * 配色面板：取色来源（跟随系统/壁纸 或 固定色板）+ 外观（跟随系统/浅色/深色）。
     *
     * <p>自己画底部抽屉，不用 AlertDialog：系统 dialog 主题在 OEM 上会被 Activity 主题里的
     * {@code alertDialogTheme} 顶掉（HyperOS 实测：深色模式下弹窗仍旧是白底），
     * 自绘以后背景 / 标题 / 按钮颜色全部来自 {@link MonetEngine.Scheme}，明暗都稳。</p>
     */
    private void showAppearanceSheet() {
        final Dialog sheet = new Dialog(this, android.R.style.Theme_Translucent_NoTitleBar);
        Window window = sheet.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.dimAmount = 0.45f;
            attrs.width = WindowManager.LayoutParams.MATCH_PARENT;
            attrs.height = WindowManager.LayoutParams.WRAP_CONTENT;
            attrs.gravity = Gravity.BOTTOM;
            window.setAttributes(attrs);
        }
        sheet.setCanceledOnTouchOutside(true);

        final int padH = ui.dp(20);
        LinearLayout card = ui.column();
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(s.containerHigh);
        float radius = ui.dp(28);
        bg.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        card.setBackground(bg);
        card.setPadding(padH, ui.dp(10), padH, ui.dp(18) + insetBottom);

        View grabber = new View(this);
        grabber.setBackground(ui.round(ui.alpha(s.onSurfaceVariant, 0.45), 2f));
        LinearLayout.LayoutParams grabberLp = new LinearLayout.LayoutParams(ui.dp(34), ui.dp(4));
        grabberLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabberLp.bottomMargin = ui.dp(14);
        card.addView(grabber, grabberLp);

        card.addView(ui.text("外观与配色", 17f, s.onSurface, true));

        TextView source = ui.section("取色");
        source.setPadding(0, ui.dp(16), 0, 0);
        card.addView(source);

        final boolean auto = prefs.monet();
        LinearLayout autoRow = ui.row();
        autoRow.setPadding(0, ui.dp(10), 0, 0);
        TextView autoChip = autoSwatch(auto);
        autoChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.setMonet(true);
                prefs.setSeed(0);
                prefs.setWallpaperSeed(0);
                applyAppearance();
            }
        });
        autoRow.addView(autoChip);
        card.addView(autoRow);

        // 8 个固定色板：两行 × 4 个（单行放不下，窄屏会被裁掉）
        LinearLayout swatchRow = null;
        for (int i = 0; i < Monet.PRESETS.length; i++) {
            if (i % 4 == 0) {
                swatchRow = ui.row();
                swatchRow.setPadding(0, ui.dp(10), 0, 0);
                card.addView(swatchRow);
            }
            final int color = Monet.PRESETS[i];
            View dot = swatch(color, !auto && prefs.seed() == color);
            dot.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    prefs.setMonet(false);
                    prefs.setSeed(color);
                    prefs.setWallpaperSeed(0);
                    applyAppearance();
                }
            });
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38));
            dotLp.leftMargin = ui.dp(10);
            swatchRow.addView(dot, dotLp);
        }

        TextView sourceNote = ui.text(Monet.sourceLabel(this) + " · 当前色 " + hexOf(prefs),
                11f, s.onSurfaceVariant);
        sourceNote.setPadding(0, ui.dp(10), 0, 0);
        card.addView(sourceNote);

        TextView themeLabel = ui.section("外观");
        themeLabel.setPadding(0, ui.dp(20), 0, 0);
        card.addView(themeLabel);

        LinearLayout nightRow = ui.row();
        nightRow.setPadding(0, ui.dp(10), 0, 0);
        int mode = prefs.night();
        String[] labels = {"跟随系统", "浅色", "深色"};
        for (int i = 0; i < labels.length; i++) {
            final int value = i;
            TextView chip = pill(labels[i],
                    mode == i ? s.primary : Color.TRANSPARENT,
                    mode == i ? s.onPrimary : s.onSurface,
                    mode == i ? 0 : s.outlineVariant);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    prefs.setNight(value);
                    applyAppearance();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(38));
            if (i > 0) {
                lp.leftMargin = ui.dp(8);
            }
            nightRow.addView(chip, lp);
        }
        card.addView(nightRow);

        Button done = new Button(this);
        done.setText("完成");
        done.setAllCaps(false);
        done.setTypeface(ui.medium());
        done.setTextSize(14.5f);
        done.setTextColor(s.onPrimary);
        done.setIncludeFontPadding(false);
        done.setMinHeight(0);
        done.setMinimumHeight(0);
        done.setMinWidth(0);
        done.setMinimumWidth(0);
        done.setStateListAnimator(null);
        done.setGravity(Gravity.CENTER);
        done.setBackground(ui.tap(s.primary, 18f));
        done.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sheet.dismiss();
            }
        });
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(48));
        doneLp.topMargin = ui.dp(20);
        card.addView(done, doneLp);

        sheet.setContentView(card);
        appearanceSheet = sheet;
        sheet.show();
    }

    private String hexOf(Prefs p) {
        int seed = p.monet() ? Monet.seed(this) : (p.seed() != 0 ? p.seed() : Monet.DEFAULT_SEED);
        return ColorMath.hex(seed).toUpperCase();
    }

    /** 「跟随系统/壁纸」那颗色块：当前配色的渐变预览 */
    private TextView autoSwatch(boolean selected) {
        TextView t = ui.text(selected ? "自动 ●" : "自动", 11.5f,
                selected ? s.onPrimary : s.onSurfaceVariant, true);
        t.setGravity(Gravity.CENTER);
        GradientDrawable bg;
        if (selected) {
            // 选中：当前配色的主色→三级色渐变，一眼看出「这就是现在的取色」
            bg = ui.gradient(s.primary, s.tertiary, Ui.R_PILL);
            t.setTextColor(s.onPrimary);
        } else {
            bg = ui.stroke(Color.TRANSPARENT, s.outlineVariant, Ui.R_PILL, 1f);
            t.setTextColor(s.onSurfaceVariant);
        }
        t.setBackground(ui.tap(bg, Ui.R_PILL));
        t.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(36));
        t.setLayoutParams(lp);
        return t;
    }

    /** 固定色板里的一个圆点 */
    private View swatch(int color, boolean selected) {
        TextView t = new TextView(this);
        GradientDrawable bg = ui.oval(color);
        GradientDrawable ring = ui.oval(Color.TRANSPARENT);
        ring.setStroke(ui.dp(2.5f), selected ? s.onSurface : Color.TRANSPARENT);
        t.setBackground(new LayerDrawable(new android.graphics.drawable.Drawable[]{bg, ring}));
        t.setContentDescription(ColorMath.hex(color));
        return t;
    }

    private void applyAppearance() {
        // 抽屉是独立窗口，不 dismiss 会浮在重建后的 Activity 上面
        if (appearanceSheet != null) {
            try {
                appearanceSheet.dismiss();
            } catch (Throwable ignored) {
            }
            appearanceSheet = null;
        }
        Monet.invalidate();
        recreate();
    }

    // ============================================================ 小控件

    private Button smallButton(String text, int bgColor, int textColor, int strokeColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(textColor);
        b.setTextSize(12.5f);
        b.setAllCaps(false);
        b.setTypeface(ui.medium());
        b.setIncludeFontPadding(false);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        b.setGravity(Gravity.CENTER);
        b.setPadding(ui.dp(8), 0, ui.dp(8), 0);
        GradientDrawable fill = strokeColor == 0
                ? ui.round(bgColor, 14f)
                : ui.stroke(bgColor, strokeColor, 14f, 1f);
        b.setBackground(ui.tap(fill, 14f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(42));
        b.setLayoutParams(lp);
        return b;
    }

    private TextView pill(String text, int bgColor, int textColor, int strokeColor) {
        TextView t = ui.text(text, 12.5f, textColor, true);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        GradientDrawable fill = strokeColor == 0
                ? ui.round(bgColor, Ui.R_PILL)
                : ui.stroke(bgColor, strokeColor, Ui.R_PILL, 1f);
        t.setBackground(ui.tap(fill, Ui.R_PILL));
        t.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        return t;
    }

    private View sectionTitle(String title, String trailing) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        row.addView(ui.section(title), ui.weight(1f, 0));
        if (trailing != null && !trailing.isEmpty()) {
            row.addView(ui.text(trailing, 11f, s.onSurfaceVariant));
        }
        return row;
    }

    private View divider(int leftDp, int rightDp) {
        View v = ui.hairline(ui.alpha(s.outlineVariant, 0.7));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.dp(0.6f)));
        lp.leftMargin = leftDp;
        lp.rightMargin = rightDp;
        v.setLayoutParams(lp);
        return v;
    }

    /** 卡片填充色：浅色用白（浮在 surface 上），深色用 containerLow（比 surface 亮一档） */
    private int cardFill() {
        return dark ? s.containerLow : s.containerLowest;
    }

    private int cardAlt() {
        return dark ? s.containerHigh : s.container;
    }

    private void styleSwitch(Switch sw) {
        sw.setShowText(false);
        sw.setTrackTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{s.primary, s.containerHighest}));
        sw.setThumbTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{s.onPrimary, s.outline}));
        sw.setMinWidth(ui.dp(40));
    }

    private Intent launchIntentOf(String pkg) {
        try {
            return getPackageManager().getLaunchIntentForPackage(pkg);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 打开目标应用一次：清掉系统的 stopped 标记，让它被重新枚举到 */
    private void launchTarget(String pkg) {
        Intent i = launchIntentOf(pkg);
        if (i == null) {
            toast("该应用没有可启动的界面");
            return;
        }
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            toast("已打开一次，返回后会自动重新检测");
        } catch (Throwable t) {
            toast("打开失败：" + t.getClass().getSimpleName());
        }
    }

    private void removeTarget(String key) {
        List<String> keep = new ArrayList<>();
        for (String id : A11y.split(prefs.daemon())) {
            if (!Health.canon(id).equals(key)) {
                keep.add(id);
            }
        }
        prefs.setDaemon(A11y.join(keep));
        draftSelectedCanon = null;
        if (keep.isEmpty() && prefs.enabled()) {
            prefs.setEnabled(false);
            KeepAlive.cancelPendingNonHeal();
            try {
                stopService(new Intent(this, DaemonService.class));
                Scheduler.cancel(this);
            } catch (Throwable ignored) {
            }
            toast("保活列表已清空，已停止保活");
        }
        refreshAsync();
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "1.1.0";
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}

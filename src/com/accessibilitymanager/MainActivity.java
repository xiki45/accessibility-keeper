package com.accessibilitymanager;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.divider.MaterialDivider;
import com.google.android.material.materialswitch.MaterialSwitch;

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
 * 主界面（Material 3 / Material You 重构）。
 *
 * <p>使用官方 MDC-Android 组件：
 * Theme.Material3.DayNight.NoActionBar + DynamicColors + EdgeToEdge +
 * CollapsingToolbarLayout (Large) + MaterialToolbar + MaterialCardView (24dp) + MaterialSwitch，
 * 所有颜色均来自 Material 3 语义 Token。</p>
 */
public class MainActivity extends AppCompatActivity {

    private static final int REQ_NOTIF = 1;
    private static final int REQ_SHIZUKU = 2;
    private static final String PERM = "android.permission.WRITE_SECURE_SETTINGS";
    private static final int MODE_AUTO = 0;      // Shizuku 优先，root 兜底
    private static final int MODE_SHIZUKU = 1;   // 只走 Shizuku
    private static final int MODE_ROOT = 2;      // 只走 root

    private Prefs prefs;

    // 根视图与滚动容器
    private View rootCoordinator;
    private View contentContainer;
    private View bottomActionBar;

    // Hero
    private RingView ring;
    private TextView heroTitle;
    private TextView heroSub;

    // 运行环境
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
    private TextView problemTitle;
    private LinearLayout problemBox;

    // 目标列表
    private LinearLayout listBox;
    private TextView countLabel;

    // 操作按钮与行为开关
    private MaterialButton shizukuBtn;
    private MaterialButton rootBtn;
    private MaterialButton revokeBtn;
    private MaterialButton actionBtn;
    private MaterialSwitch bootSwitch;
    private MaterialSwitch toastSwitch;
    private TextView footerText;

    // Insets 状态
    private int navBarBottomInset;
    private int bottomBarHeight;

    private final List<A11y.Item> items = new ArrayList<>();
    private final List<MaterialSwitch> switches = new ArrayList<>();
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
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        setContentView(R.layout.activity_main);

        bindViews();
        setupToolbar();
        setupInsets();
        setupBehaviorControls();
        setupRingColors();
        styleActionButton(prefs.enabled());
        requestNotifPermissionIfNeeded();

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener);
            Shizuku.addBinderReceivedListenerSticky(binderListener);
            ShizukuProvider.requestBinderForNonProviderProcess(this);
            tryFetchBinderFromProvider();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (prefs != null && prefs.enabled() && A11y.canWrite(this)) {
            try {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        KeepAlive.check(MainActivity.this.getApplicationContext(), false);
                    }
                });
            } catch (Throwable ignored) {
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

    // =========================================================== 视图绑定与初始化

    private void bindViews() {
        rootCoordinator = findViewById(R.id.root_coordinator);
        contentContainer = findViewById(R.id.content_container);
        bottomActionBar = findViewById(R.id.bottom_action_bar);

        ring = findViewById(R.id.ring_view);
        heroTitle = findViewById(R.id.hero_title);
        heroSub = findViewById(R.id.hero_sub);

        permDot = findViewById(R.id.dot_perm);
        shzDot = findViewById(R.id.dot_shizuku);
        svcDot = findViewById(R.id.dot_service);
        healthDot = findViewById(R.id.dot_health);
        permValue = findViewById(R.id.val_perm);
        shzValue = findViewById(R.id.val_shizuku);
        svcValue = findViewById(R.id.val_service);
        healthValue = findViewById(R.id.val_health);
        healthHint = findViewById(R.id.health_hint);

        problemTitle = findViewById(R.id.problem_title);
        problemBox = findViewById(R.id.problem_container);

        listBox = findViewById(R.id.service_list_container);
        countLabel = findViewById(R.id.count_label);

        shizukuBtn = findViewById(R.id.btn_shizuku);
        rootBtn = findViewById(R.id.btn_root);
        revokeBtn = findViewById(R.id.btn_revoke);
        actionBtn = findViewById(R.id.btn_action);

        bootSwitch = findViewById(R.id.switch_boot);
        toastSwitch = findViewById(R.id.switch_toast);
        footerText = findViewById(R.id.footer_text);

        shizukuBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activateByShizuku();
            }
        });
        rootBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                grantByRoot();
            }
        });
        revokeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                revokePermission();
            }
        });
        actionBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleService();
            }
        });

        footerText.setText("v" + appVersion() + " · Material 3 · Dynamic Color · 不联网");
    }

    private void setupToolbar() {
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setOnMenuItemClickListener(new Toolbar.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                if (item.getItemId() == R.id.action_appearance) {
                    showAppearanceDialog();
                    return true;
                }
                return false;
            }
        });
    }

    private void setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootCoordinator,
                new androidx.core.view.OnApplyWindowInsetsListener() {
                    @Override
                    public WindowInsetsCompat onApplyWindowInsets(View v, WindowInsetsCompat insets) {
                        Insets bars = insets.getInsets(
                                WindowInsetsCompat.Type.systemBars()
                                        | WindowInsetsCompat.Type.displayCutout());
                        navBarBottomInset = bars.bottom;
                        bottomActionBar.setPadding(0, 0, 0, navBarBottomInset);
                        updateContentBottomPadding();
                        return insets;
                    }
                });

        bottomActionBar.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                int height = bottom - top;
                if (height != bottomBarHeight) {
                    bottomBarHeight = height;
                    updateContentBottomPadding();
                }
            }
        });
    }

    private void updateContentBottomPadding() {
        int extra = dp(24);
        int bottom = Math.max(bottomBarHeight, dp(80) + navBarBottomInset) + extra;
        contentContainer.setPadding(
                contentContainer.getPaddingLeft(),
                contentContainer.getPaddingTop(),
                contentContainer.getPaddingRight(),
                bottom);
    }

    private void setupBehaviorControls() {
        bootSwitch.setChecked(prefs.boot());
        bootSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setBoot(isChecked);
            }
        });
        findViewById(R.id.row_boot).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                bootSwitch.toggle();
            }
        });

        toastSwitch.setChecked(prefs.toast());
        toastSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setToast(isChecked);
            }
        });
        findViewById(R.id.row_toast).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toastSwitch.toggle();
            }
        });

        findViewById(R.id.row_autostart).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAutoStartSettings();
            }
        });
    }

    private void setupRingColors() {
        int primary = colorAttr(com.google.android.material.R.attr.colorPrimary);
        int onPrimaryContainer = colorAttr(com.google.android.material.R.attr.colorOnPrimaryContainer);
        int track = MaterialColors.compositeARGBWithAlpha(primary, 45);
        int sub = MaterialColors.compositeARGBWithAlpha(onPrimaryContainer, 185);
        ring.setColors(track, primary, onPrimaryContainer, sub);
        ring.setData("—", "待启动", 0f, false);
    }

    private void showAppearanceDialog() {
        final String[] labels = {"跟随系统", "浅色", "深色"};
        int current = prefs.night();
        if (current < 0 || current >= labels.length) {
            current = Monet.NIGHT_FOLLOW;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.appearance_title)
                .setSingleChoiceItems(labels, current, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        prefs.setNight(which);
                        KeeperApp.applyNightMode(which);
                        dialog.dismiss();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void styleActionButton(boolean running) {
        if (actionBtn == null) {
            return;
        }
        if (running) {
            int bg = colorAttr(com.google.android.material.R.attr.colorSecondaryContainer);
            int fg = colorAttr(com.google.android.material.R.attr.colorOnSecondaryContainer);
            actionBtn.setText(R.string.btn_stop);
            actionBtn.setBackgroundTintList(ColorStateList.valueOf(bg));
            actionBtn.setTextColor(fg);
        } else {
            int bg = colorAttr(com.google.android.material.R.attr.colorPrimary);
            int fg = colorAttr(com.google.android.material.R.attr.colorOnPrimary);
            actionBtn.setText(R.string.btn_start);
            actionBtn.setBackgroundTintList(ColorStateList.valueOf(bg));
            actionBtn.setTextColor(fg);
        }
    }

    private void setStatus(View dot, TextView value, String text, int color) {
        if (value != null) {
            value.setText(text);
            value.setTextColor(color);
        }
        if (dot != null) {
            dot.setBackgroundTintList(ColorStateList.valueOf(color));
        }
    }

    // =========================================================== 状态刷新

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
            refreshing = false;
            pendingRefresh = false;
        }
    }

    private void applyStatus(boolean canWrite, boolean shizukuAlive, boolean shizukuGranted,
                             boolean enabled, boolean configured, boolean running, String daemon) {
        int targetCount = A11y.split(daemon).size();
        int cOk = colorAttr(com.google.android.material.R.attr.colorPrimary);
        int cWarn = colorAttr(com.google.android.material.R.attr.colorTertiary);
        int cErr = colorAttr(com.google.android.material.R.attr.colorError);
        int cMuted = colorAttr(com.google.android.material.R.attr.colorOnSurfaceVariant);

        if (canWrite) {
            setStatus(permDot, permValue, "已授予", cOk);
        } else {
            setStatus(permDot, permValue, "未授予", cErr);
        }

        shizukuBtn.setAlpha(canWrite ? 0.6f : 1f);
        rootBtn.setAlpha(canWrite ? 0.6f : 1f);
        revokeBtn.setEnabled(canWrite);
        revokeBtn.setAlpha(canWrite ? 1f : 0.4f);

        if (!shizukuAlive) {
            setStatus(shzDot, shzValue, "未运行", cMuted);
        } else if (shizukuGranted) {
            setStatus(shzDot, shzValue, "已连接", cOk);
        } else {
            setStatus(shzDot, shzValue, "等待授权", cWarn);
        }

        if (running) {
            setStatus(svcDot, svcValue, "运行中 · " + targetCount, cOk);
        } else if (configured) {
            setStatus(svcDot, svcValue, "等待拉起", cWarn);
        } else {
            setStatus(svcDot, svcValue, "已停止", cMuted);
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

    private void updateHealth(Health.Report rep, boolean configured) {
        int cOk = colorAttr(com.google.android.material.R.attr.colorPrimary);
        int cWarn = colorAttr(com.google.android.material.R.attr.colorTertiary);
        int cErr = colorAttr(com.google.android.material.R.attr.colorError);
        int cMuted = colorAttr(com.google.android.material.R.attr.colorOnSurfaceVariant);

        if (!configured) {
            setStatus(healthDot, healthValue, "—", cMuted);
            showHint(null, cWarn);
            updateRing(null, false);
            return;
        }
        if (rep == null) {
            setStatus(healthDot, healthValue, "未知", cMuted);
            showHint(null, cWarn);
            updateRing(null, true);
            return;
        }

        String text;
        int color;
        String hint = null;
        if (rep.uninstalled > 0) {
            text = rep.uninstalled + " 个已卸载";
            color = cErr;
            hint = rep.labels(Health.GONE_UNINSTALLED) + " 的应用已卸载，已自动移出保活列表";
        } else if (rep.goneComponent > 0) {
            text = rep.goneComponent + " 个服务失效";
            color = cErr;
            hint = rep.labels(Health.GONE_COMPONENT)
                    + " 的无障碍服务已不存在或被禁用，可在下面点「从保活列表移除」";
        } else if (rep.suspended > 0) {
            text = rep.suspended + " 个已停用";
            color = cWarn;
            hint = rep.labels(Health.SUSPENDED)
                    + " 处于停用状态（force-stop），打开一次该应用即可恢复";
        } else if (rep.suppressed > 0) {
            text = rep.suppressed + " 个受抑制";
            color = cWarn;
            hint = rep.labels(Health.SUPPRESSED)
                    + " 同时掉线，疑似系统级抑制（自动化工具或框架重建），暂不重绑";
        } else if (!rep.a11yOn) {
            text = "无障碍已关闭";
            color = cErr;
            hint = "系统无障碍总开关被关掉了，保活对象无法运行，请到系统设置里重新打开";
        } else if (rep.notRunning > 0) {
            text = rep.notRunning + " 个掉线";
            color = cWarn;
            hint = rep.labels(Health.NOT_RUNNING)
                    + " 已在无障碍设置中启用，但系统没有重新 Bind（进程被杀后会被标记为 crashed）："
                    + "保活会自动重置一次绑定并重新拉起；仍失败就打开一次该应用，"
                    + "并检查省电「无限制」/自启动";
        } else if (rep.needWrite > 0) {
            text = rep.needWrite + " 个待恢复";
            color = cWarn;
            hint = "下一轮巡检会自动写回；若写入后反复被系统撤回，会暂停 5 分钟并在通知里说明原因";
        } else {
            text = "全部正常 · " + rep.aliveCount;
            color = cOk;
        }
        setStatus(healthDot, healthValue, text, color);
        showHint(hint, color);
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

    private void showHint(String text, int color) {
        if (text == null || text.isEmpty()) {
            healthHint.setVisibility(View.GONE);
            return;
        }
        healthHint.setText(text);
        healthHint.setTextColor(color);
        healthHint.setVisibility(View.VISIBLE);
    }

    // =========================================================== 待处理卡片

    private void refreshProblems(Health.Report rep) {
        problemBox.removeAllViews();
        if (rep == null || !prefs.enabled()) {
            problemBox.setVisibility(View.GONE);
            problemTitle.setVisibility(View.GONE);
            return;
        }
        LayoutInflater inflater = LayoutInflater.from(this);
        int shown = 0;
        for (Health.Entry e : rep.entries) {
            if (e.state != Health.NOT_RUNNING && e.state != Health.SUSPENDED
                    && e.state != Health.SUPPRESSED && e.state != Health.GONE_COMPONENT) {
                continue;
            }
            View card = buildProblemCard(inflater, e);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (shown > 0) {
                lp.topMargin = dp(10);
            }
            problemBox.addView(card, lp);
            shown++;
        }
        problemBox.setVisibility(shown > 0 ? View.VISIBLE : View.GONE);
        problemTitle.setText(shown > 0 ? "需要处理 · " + shown : getString(R.string.section_problems));
        problemTitle.setVisibility(shown > 0 ? View.VISIBLE : View.GONE);
    }

    private View buildProblemCard(LayoutInflater inflater, final Health.Entry e) {
        View card = inflater.inflate(R.layout.item_problem, problemBox, false);
        boolean isError = (e.state == Health.GONE_COMPONENT || e.state == Health.GONE_UNINSTALLED);
        int accent = colorAttr(isError
                ? com.google.android.material.R.attr.colorError
                : com.google.android.material.R.attr.colorTertiary);
        int badgeBg = colorAttr(isError
                ? com.google.android.material.R.attr.colorErrorContainer
                : com.google.android.material.R.attr.colorTertiaryContainer);
        int badgeFg = colorAttr(isError
                ? com.google.android.material.R.attr.colorOnErrorContainer
                : com.google.android.material.R.attr.colorOnTertiaryContainer);

        View bar = card.findViewById(R.id.problem_bar);
        bar.setBackgroundTintList(ColorStateList.valueOf(accent));

        TextView nameView = card.findViewById(R.id.problem_name);
        String name = (e.label == null || e.label.isEmpty()) ? e.pkg : e.label;
        nameView.setText(name);

        TextView badge = card.findViewById(R.id.problem_badge);
        badge.setText(stateName(e.state));
        badge.setTextColor(badgeFg);
        badge.setBackgroundTintList(ColorStateList.valueOf(badgeBg));

        TextView reasonView = card.findViewById(R.id.problem_reason);
        if (e.state == Health.NOT_RUNNING) {
            reasonView.setText("无障碍绑定已失效（进程被杀后 framework 会标记 crashed，不会自行重 Bind）："
                    + "保活会自动重置一次绑定；仍失败就打开一次该应用，并检查省电「无限制」/自启动");
        } else {
            reasonView.setText(TextUtils.isEmpty(e.detail) ? "该服务当前不可用" : e.detail);
        }

        MaterialButton openBtn = card.findViewById(R.id.btn_open_target);
        boolean canOpen = e.state != Health.GONE_COMPONENT
                && e.state != Health.SUPPRESSED
                && launchIntentOf(e.pkg) != null;
        if (canOpen) {
            openBtn.setVisibility(View.VISIBLE);
            openBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    launchTarget(e.pkg);
                }
            });
        } else {
            openBtn.setVisibility(View.GONE);
        }

        MaterialButton removeBtn = card.findViewById(R.id.btn_remove_target);
        removeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                removeTarget(e.key);
            }
        });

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

    // =========================================================== 保活目标列表

    private void renderServices(List<A11y.Item> loaded, String daemon) {
        listBox.removeAllViews();
        items.clear();
        switches.clear();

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

        countLabel.setText(items.isEmpty() ? "" : selectedCanon.size() + " / " + items.size());

        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("设备上还没有安装任何无障碍服务");
            empty.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
            empty.setTextColor(colorAttr(com.google.android.material.R.attr.colorOnSurfaceVariant));
            int pad = dp(18);
            empty.setPadding(pad, pad, pad, pad);
            listBox.addView(empty);
            return;
        }

        LayoutInflater inflater = LayoutInflater.from(this);
        int[] avatarBgAttrs = {
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorSecondaryContainer,
                com.google.android.material.R.attr.colorTertiaryContainer
        };
        int[] avatarFgAttrs = {
                com.google.android.material.R.attr.colorOnPrimaryContainer,
                com.google.android.material.R.attr.colorOnSecondaryContainer,
                com.google.android.material.R.attr.colorOnTertiaryContainer
        };

        for (int i = 0; i < items.size(); i++) {
            final A11y.Item item = items.get(i);
            View row = inflater.inflate(R.layout.item_service, listBox, false);

            TextView avatar = row.findViewById(R.id.service_avatar);
            int hash = Math.abs(item.pkg == null ? item.id.hashCode() : item.pkg.hashCode());
            int toneIdx = hash % avatarBgAttrs.length;
            avatar.setText(initialOf(item.label));
            avatar.setBackgroundTintList(ColorStateList.valueOf(colorAttr(avatarBgAttrs[toneIdx])));
            avatar.setTextColor(colorAttr(avatarFgAttrs[toneIdx]));

            TextView nameView = row.findViewById(R.id.service_name);
            nameView.setText(item.label);

            TextView idView = row.findViewById(R.id.service_id);
            idView.setText(item.id);

            final MaterialSwitch sw = row.findViewById(R.id.service_switch);
            sw.setChecked(selectedCanon.contains(Health.canon(item.id)));
            sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    onServiceCheckChanged();
                }
            });
            switches.add(sw);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sw.toggle();
                }
            });

            listBox.addView(row);

            if (i < items.size() - 1) {
                MaterialDivider divider = new MaterialDivider(this);
                divider.setDividerColor(colorAttr(com.google.android.material.R.attr.colorOutlineVariant));
                divider.setDividerInsetStart(dp(70));
                divider.setDividerInsetEnd(dp(16));
                listBox.addView(divider);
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

    private void onServiceCheckChanged() {
        List<String> chosen = new ArrayList<>();
        Set<String> chosenCanon = new LinkedHashSet<>();
        for (int i = 0; i < switches.size() && i < items.size(); i++) {
            if (switches.get(i).isChecked()) {
                chosen.add(items.get(i).id);
                chosenCanon.add(Health.canon(items.get(i).id));
            }
        }
        countLabel.setText(items.isEmpty() ? "" : chosen.size() + " / " + items.size());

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

    // =========================================================== 权限激活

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

    private void runPrivileged(final String cmd, final int mode, final Boolean expectCanWrite,
                               final String okMsg, final String errMsg,
                               final Runnable onSuccess) {
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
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

    private void resumeAfterActivation() {
        if (!prefs.daemon().isEmpty()) {
            prefs.setEnabled(true);
            KeepAlive.resetBackoff();
        }
        maybeStartService();
        refreshAsync();
    }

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

    // =========================================================== 保活控制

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
        for (int i = 0; i < switches.size(); i++) {
            if (switches.get(i).isChecked() && i < items.size()) {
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

    // =========================================================== 工具方法

    private int colorAttr(int attr) {
        return MaterialColors.getColor(rootCoordinator, attr);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private Intent launchIntentOf(String pkg) {
        try {
            return getPackageManager().getLaunchIntentForPackage(pkg);
        } catch (Throwable t) {
            return null;
        }
    }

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
            return "1.2.0";
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}

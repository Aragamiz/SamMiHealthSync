package io.github.aragamiz.sammihealthsync;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private SyncConfig config;
    private Palette pal;
    private TextView statusView;
    private TextView logView;
    private Button syncBtn;
    private Button probeBtn;
    private final Map<SyncContract.SyncCategory, TextView> dirBadges = new EnumMap<>(SyncContract.SyncCategory.class);
    private TextView lookbackBtn;
    private TextView autoSyncBtn;
    private TextView updatePill;
    private volatile boolean updateCheckRunning = false;

    /** Hooked by HookEntry to return true when LSPosed module is active. */
    public static boolean isModuleActive() {
        return false;
    }

    /** Material You (Monet) dynamic color palette with automatic dark/light theme support. */
    private static final class Palette {
        final boolean dark;
        final int bg;
        final int surface;
        final int surfaceAlt;
        final int primary;
        final int primaryContainer;
        final int onPrimary;
        final int onPrimaryContainer;
        final int secondary;
        final int secondaryContainer;
        final int onSecondaryContainer;
        final int tertiary;
        final int tertiaryContainer;
        final int onTertiaryContainer;
        final int textPrimary;
        final int textSecondary;
        final int divider;

        Palette(Activity act) {
            int uiMode = act.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            this.dark = (uiMode == Configuration.UI_MODE_NIGHT_YES);
            boolean monet = Build.VERSION.SDK_INT >= 31;

            if (monet) {
                if (dark) {
                    bg = resColor(act, android.R.color.system_neutral1_900, 0xFF111318);
                    surface = resColor(act, android.R.color.system_neutral1_800, 0xFF1D2026);
                    surfaceAlt = resColor(act, android.R.color.system_neutral2_800, 0xFF282B33);
                    primary = resColor(act, android.R.color.system_accent1_200, 0xFFA8C7FA);
                    onPrimary = resColor(act, android.R.color.system_accent1_900, 0xFF062E6F);
                    primaryContainer = resColor(act, android.R.color.system_accent1_700, 0xFF1E3A5F);
                    onPrimaryContainer = resColor(act, android.R.color.system_accent1_100, 0xFFD3E3FD);
                    secondary = resColor(act, android.R.color.system_accent2_200, 0xFFCCC2DC);
                    secondaryContainer = resColor(act, android.R.color.system_accent2_700, 0xFF3E354B);
                    onSecondaryContainer = resColor(act, android.R.color.system_accent2_100, 0xFFE8DEF8);
                    tertiary = resColor(act, android.R.color.system_accent3_200, 0xFFFFB77C);
                    tertiaryContainer = resColor(act, android.R.color.system_accent3_700, 0xFF5C3310);
                    onTertiaryContainer = resColor(act, android.R.color.system_accent3_100, 0xFFFFDCC2);
                    textPrimary = resColor(act, android.R.color.system_neutral1_50, 0xFFF2F4F8);
                    textSecondary = resColor(act, android.R.color.system_neutral2_300, 0xFFAAB2C0);
                    divider = 0x26FFFFFF;
                } else {
                    bg = resColor(act, android.R.color.system_neutral1_50, 0xFFF5F7FB);
                    surface = resColor(act, android.R.color.system_neutral1_0, 0xFFFFFFFF);
                    surfaceAlt = resColor(act, android.R.color.system_neutral2_100, 0xFFEEF1F6);
                    primary = resColor(act, android.R.color.system_accent1_600, 0xFF0A66C2);
                    onPrimary = Color.WHITE;
                    primaryContainer = resColor(act, android.R.color.system_accent1_100, 0xFFE3EFFD);
                    onPrimaryContainer = resColor(act, android.R.color.system_accent1_800, 0xFF08427D);
                    secondary = resColor(act, android.R.color.system_accent2_600, 0xFF2D6A4F);
                    secondaryContainer = resColor(act, android.R.color.system_accent2_100, 0xFFE2F5EB);
                    onSecondaryContainer = resColor(act, android.R.color.system_accent2_800, 0xFF1B4332);
                    tertiary = resColor(act, android.R.color.system_accent3_600, 0xFFD45200);
                    tertiaryContainer = resColor(act, android.R.color.system_accent3_100, 0xFFFFE8D6);
                    onTertiaryContainer = resColor(act, android.R.color.system_accent3_800, 0xFF7A2E00);
                    textPrimary = resColor(act, android.R.color.system_neutral1_900, 0xFF1A1C1E);
                    textSecondary = resColor(act, android.R.color.system_neutral2_600, 0xFF5F6876);
                    divider = 0x1A000000;
                }
            } else {
                bg = dark ? 0xFF111318 : 0xFFF4F6F9;
                surface = dark ? 0xFF1C1F26 : 0xFFFFFFFF;
                surfaceAlt = dark ? 0xFF262A34 : 0xFFF0F2F6;
                primary = dark ? 0xFF8AB4F8 : 0xFF0A66C2;
                onPrimary = dark ? 0xFF072B59 : Color.WHITE;
                primaryContainer = dark ? 0xFF1E3A5F : 0xFFE8F1FC;
                onPrimaryContainer = dark ? 0xFFD3E3FD : 0xFF0A66C2;
                secondary = dark ? 0xFF81C995 : 0xFF027A48;
                secondaryContainer = dark ? 0xFF163D2B : 0xFFECFDF3;
                onSecondaryContainer = dark ? 0xFFB7F4D0 : 0xFF027A48;
                tertiary = dark ? 0xFFFFB77C : 0xFFD45200;
                tertiaryContainer = dark ? 0xFF4F2B0D : 0xFFFFF2E8;
                onTertiaryContainer = dark ? 0xFFFFDCC2 : 0xFFD45200;
                textPrimary = dark ? 0xFFF2F4F8 : 0xFF1A1C1E;
                textSecondary = dark ? 0xFFA0A8B8 : 0xFF667085;
                divider = dark ? 0x26FFFFFF : 0x1A000000;
            }
        }

        private static int resColor(Activity act, int resId, int fallback) {
            try {
                return act.getResources().getColor(resId, act.getTheme());
            } catch (Throwable t) {
                return fallback;
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        config = SyncConfig.load(this);
        buildUi();
        refreshEnvironment();
        maybeShowOnboarding(false);
        maybeAutoCheckUpdate();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        String oldLog = logView != null && logView.getText() != null ? logView.getText().toString() : null;
        buildUi();
        if (oldLog != null) logView.setText(oldLog);
        refreshEnvironment();
    }

    private void buildUi() {
        pal = new Palette(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(pal.bg);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(42), dp(16), dp(32));
        scroll.addView(root);

        // Header
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("SamMiHealthSync");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 25);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(pal.textPrimary);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        updatePill = makePill("检查更新", pal.secondaryContainer, pal.onSecondaryContainer);
        LinearLayout.LayoutParams lpUpd = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpUpd.rightMargin = dp(8);
        updatePill.setLayoutParams(lpUpd);
        updatePill.setOnClickListener(v -> checkForUpdates(true));

        TextView guidePill = makePill("使用引导", pal.primaryContainer, pal.onPrimaryContainer);
        guidePill.setOnClickListener(v -> maybeShowOnboarding(true));

        headerRow.addView(title);
        headerRow.addView(updatePill);
        headerRow.addView(guidePill);
        root.addView(headerRow);

        TextView sub = new TextView(this);
        sub.setText("v0.2.0 · 三星健康 ↔ 小米运动健康双向按类互通");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setTextColor(pal.textSecondary);
        sub.setPadding(0, dp(3), 0, dp(16));
        root.addView(sub);

        // 1. Status Card
        LinearLayout statusCard = makeCard();
        statusCard.addView(makeSectionTitle("运行环境状态"));
        statusView = new TextView(this);
        statusView.setText("检测中...");
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setTextColor(pal.textPrimary);
        statusView.setLineSpacing(dp(4), 1f);
        statusCard.addView(statusView);
        root.addView(statusCard);

        // 2. Virtual Watch Card
        LinearLayout vwCard = makeCard();
        vwCard.addView(makeSectionTitle("小米端虚拟手表设备"));

        LinearLayout vwRow = new LinearLayout(this);
        vwRow.setOrientation(LinearLayout.HORIZONTAL);
        vwRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView vwLabel = new TextView(this);
        vwLabel.setText("在小米运动健康中虚拟 Galaxy Watch 数据源");
        vwLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        vwLabel.setTextColor(pal.textPrimary);
        vwLabel.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch vwSwitch = new Switch(this);
        vwSwitch.setChecked(config.virtualWatchEnabled);
        vwSwitch.setThumbTintList(ColorStateList.valueOf(pal.primary));
        vwSwitch.setTrackTintList(ColorStateList.valueOf(pal.primaryContainer));
        vwSwitch.setOnCheckedChangeListener((btn, checked) -> {
            config.virtualWatchEnabled = checked;
            config.save(this);
        });
        vwRow.addView(vwLabel);
        vwRow.addView(vwSwitch);
        vwCard.addView(vwRow);

        LinearLayout vwNameRow = new LinearLayout(this);
        vwNameRow.setOrientation(LinearLayout.HORIZONTAL);
        vwNameRow.setGravity(Gravity.CENTER_VERTICAL);
        vwNameRow.setPadding(0, dp(10), 0, 0);

        EditText vwInput = new EditText(this);
        vwInput.setText(config.virtualWatchName);
        vwInput.setHint("虚拟手表名称 (如 Galaxy Watch)");
        vwInput.setHintTextColor(pal.textSecondary);
        vwInput.setSingleLine(true);
        vwInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        vwInput.setTextColor(pal.textPrimary);
        vwInput.setBackground(makeRoundedBg(pal.surfaceAlt, dp(10)));
        vwInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams lpInput = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpInput.rightMargin = dp(8);
        vwInput.setLayoutParams(lpInput);
        vwInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                config.virtualWatchName = s.toString().trim();
                config.save(MainActivity.this);
            }
        });

        Button vwApplyBtn = makeSmallButton("立即生效", pal.primary, pal.onPrimary);
        vwApplyBtn.setOnClickListener(v -> runInBackground(() ->
                SyncCoordinator.applyVirtualWatchOnly(config, this::appendLog)));

        vwNameRow.addView(vwInput);
        vwNameRow.addView(vwApplyBtn);
        vwCard.addView(vwNameRow);
        root.addView(vwCard);

        // 3. Per-Category Direction Card
        LinearLayout catCard = makeCard();
        catCard.addView(makeSectionTitle("分项同步方向（初始默认关闭 · 点击标签切换）"));
        dirBadges.clear();
        SyncContract.SyncCategory[] cats = SyncContract.SyncCategory.values();
        for (int i = 0; i < cats.length; i++) {
            catCard.addView(makeCategoryRow(cats[i]));
            if (i < cats.length - 1) {
                View div = new View(this);
                div.setBackgroundColor(pal.divider);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
                div.setLayoutParams(dlp);
                catCard.addView(div);
            }
        }
        root.addView(catCard);

        // 4. Sync Options Card
        LinearLayout optCard = makeCard();
        optCard.addView(makeSectionTitle("同步范围与定时"));

        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setGravity(Gravity.CENTER_VERTICAL);

        lookbackBtn = makePill("回溯: " + config.lookbackDays + " 天", pal.primaryContainer, pal.onPrimaryContainer);
        lookbackBtn.setOnClickListener(v -> {
            int[] choices = {7, 30, 90, 365};
            int next = choices[0];
            for (int i = 0; i < choices.length; i++) {
                if (choices[i] == config.lookbackDays) {
                    next = choices[(i + 1) % choices.length];
                    break;
                }
            }
            config.lookbackDays = next;
            config.save(this);
            lookbackBtn.setText("回溯: " + config.lookbackDays + " 天");
        });

        autoSyncBtn = makePill(formatAutoSync(config.autoSyncIntervalMin), pal.secondaryContainer, pal.onSecondaryContainer);
        LinearLayout.LayoutParams lpAuto = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpAuto.leftMargin = dp(10);
        autoSyncBtn.setLayoutParams(lpAuto);
        autoSyncBtn.setOnClickListener(v -> {
            int[] choices = {0, 30, 60, 120, 240};
            int next = choices[0];
            for (int i = 0; i < choices.length; i++) {
                if (choices[i] == config.autoSyncIntervalMin) {
                    next = choices[(i + 1) % choices.length];
                    break;
                }
            }
            config.autoSyncIntervalMin = next;
            config.save(this);
            HealthSyncJobService.scheduleOrCancel(this, next);
            autoSyncBtn.setText(formatAutoSync(next));
        });

        optRow.addView(lookbackBtn);
        optRow.addView(autoSyncBtn);
        optCard.addView(optRow);
        root.addView(optCard);

        // 5. Action Buttons
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.bottomMargin = dp(12);
        actions.setLayoutParams(actLp);

        syncBtn = makePrimaryButton("立即执行双向同步", pal.primary, pal.onPrimary);
        LinearLayout.LayoutParams lpSync = new LinearLayout.LayoutParams(0, dp(48), 1.4f);
        syncBtn.setLayoutParams(lpSync);
        syncBtn.setOnClickListener(v -> runInBackground(() ->
                SyncCoordinator.runSync(this, config, this::appendLog)));

        probeBtn = makePrimaryButton("探测双端通道", pal.surfaceAlt, pal.textPrimary);
        LinearLayout.LayoutParams lpProbe = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lpProbe.leftMargin = dp(10);
        probeBtn.setLayoutParams(lpProbe);
        probeBtn.setOnClickListener(v -> runInBackground(() ->
                SyncCoordinator.probeChannels(config, this::appendLog)));

        actions.addView(syncBtn);
        actions.addView(probeBtn);
        root.addView(actions);

        // 6. Log Card
        LinearLayout logCard = makeCard();
        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        logHeader.setPadding(0, 0, 0, dp(8));

        TextView logTitle = new TextView(this);
        logTitle.setText("执行日志");
        logTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        logTitle.setTypeface(Typeface.DEFAULT_BOLD);
        logTitle.setTextColor(pal.primary);
        logTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView exportLogPill = makePill("导出日志", pal.surfaceAlt, pal.textPrimary);
        exportLogPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        exportLogPill.setPadding(dp(10), dp(5), dp(10), dp(5));
        exportLogPill.setOnClickListener(v -> exportLogs());

        logHeader.addView(logTitle);
        logHeader.addView(exportLogPill);
        logCard.addView(logHeader);

        logView = new TextView(this);
        logView.setText("等待操作...\n提示：所有同步项默认关闭，请按需切换方向后再点击同步。");
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(pal.textSecondary);
        logView.setLineSpacing(dp(3), 1f);
        logCard.addView(logView);
        root.addView(logCard);

        setContentView(scroll);
        applySystemBars();
    }

    private void applySystemBars() {
        try {
            Window w = getWindow();
            w.setStatusBarColor(pal.bg);
            w.setNavigationBarColor(pal.bg);
            if (Build.VERSION.SDK_INT >= 30 && w.getDecorView() != null) {
                WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ctrl.setSystemBarsAppearance(pal.dark ? 0 : mask, mask);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void refreshEnvironment() {
        io.execute(() -> {
            boolean lsp = isModuleActive();
            boolean root = RootShell.isRootGranted();
            String sVer = getVersion(SyncContract.PKG_SHEALTH);
            String mVer = getVersion(SyncContract.PKG_MIHEALTH);
            String themeInfo = (pal.dark ? "深色" : "浅色") + (Build.VERSION.SDK_INT >= 31 ? " · 莫奈动态取色" : "");
            String text = "LSPosed 模块状态: " + (lsp ? "已激活" : "未激活 (请在 LSPosed 启用并重启目标 App)") + "\n" +
                    "Root 权限: " + (root ? "已授权" : "未授权") + "\n" +
                    "三星健康: " + (sVer != null ? "v" + sVer : "未安装") + "  |  小米健康: " + (mVer != null ? "v" + mVer : "未安装") + "\n" +
                    "界面主题: " + themeInfo;
            runOnUiThread(() -> statusView.setText(text));
        });
    }

    private View makeCategoryRow(SyncContract.SyncCategory cat) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.rightMargin = dp(8);
        textCol.setLayoutParams(tlp);

        TextView t = new TextView(this);
        t.setText(cat.title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(cat.comingSoon ? pal.textSecondary : pal.textPrimary);

        TextView d = new TextView(this);
        d.setText(cat.desc);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        d.setTextColor(pal.textSecondary);

        textCol.addView(t);
        textCol.addView(d);

        TextView badge = new TextView(this);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(dp(12), dp(6), dp(12), dp(6));
        badge.setGravity(Gravity.CENTER);
        if (cat.comingSoon) {
            badge.setText("下个版本更新");
            badge.setBackground(makeRoundedBg(pal.surfaceAlt, dp(14)));
            badge.setTextColor(pal.textSecondary);
        } else {
            updateBadge(badge, config.getDirection(cat));
            badge.setOnClickListener(v -> {
                SyncContract.SyncDirection next = cat.nextDirection(config.getDirection(cat));
                config.directions.put(cat, next);
                config.save(this);
                updateBadge(badge, next);
            });
        }
        dirBadges.put(cat, badge);

        row.addView(textCol);
        row.addView(badge);
        return row;
    }

    private void updateBadge(TextView badge, SyncContract.SyncDirection dir) {
        badge.setText(dir.label);
        int bg, fg;
        switch (dir) {
            case S2M:
                bg = pal.primaryContainer; fg = pal.onPrimaryContainer; break;
            case M2S:
                bg = pal.tertiaryContainer; fg = pal.onTertiaryContainer; break;
            case BOTH:
                bg = pal.secondaryContainer; fg = pal.onSecondaryContainer; break;
            default:
                bg = pal.surfaceAlt; fg = pal.textSecondary; break;
        }
        badge.setBackground(makeRoundedBg(bg, dp(14)));
        badge.setTextColor(fg);
    }

    private void runInBackground(Runnable task) {
        syncBtn.setEnabled(false);
        probeBtn.setEnabled(false);
        logView.setText("");
        io.execute(() -> {
            try {
                task.run();
            } catch (Throwable t) {
                appendLog("[异常] " + t.getMessage());
            } finally {
                runOnUiThread(() -> {
                    syncBtn.setEnabled(true);
                    probeBtn.setEnabled(true);
                });
            }
        });
    }

    private void appendLog(String line) {
        runOnUiThread(() -> {
            CharSequence cur = logView.getText();
            if (cur == null || cur.length() == 0) logView.setText(line);
            else logView.setText(cur + "\n" + line);
        });
    }

    private String getVersion(String pkg) {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(pkg, 0);
            return pi.versionName;
        } catch (Throwable t) { return null; }
    }

    private String formatAutoSync(int min) {
        return min <= 0 ? "定时同步: 关闭" : "定时同步: 每 " + min + " 分钟";
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(makeRoundedBg(pal.surface, dp(18)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(pal.primary);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private TextView makePill(String text, int bg, int fg) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(fg);
        tv.setPadding(dp(14), dp(8), dp(14), dp(8));
        tv.setBackground(makeRoundedBg(bg, dp(14)));
        return tv;
    }

    private Button makePrimaryButton(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(makeRoundedBg(bg, dp(16)));
        return b;
    }

    private Button makeSmallButton(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setBackground(makeRoundedBg(bg, dp(12)));
        return b;
    }

    private GradientDrawable makeRoundedBg(int color, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    private void maybeShowOnboarding(boolean force) {
        SharedPreferences sp = getSharedPreferences("sammihealthsync_prefs", MODE_PRIVATE);
        if (!force && sp.getBoolean("onboarding_done", false)) return;

        String msg = "欢迎使用 SamMiHealthSync v0.2.0！\n\n" +
                "1. 启用 LSPosed 模块\n" +
                "本模块已声明静态作用域（三星健康、小米运动健康、本应用）。请在 LSPosed 中开启模块后，强停一次三星健康与小米运动健康。\n\n" +
                "2. 授予 Root 权限\n" +
                "请在 KernelSU / Magisk 中授权本应用 Root，用于无头唤醒双端通道与安全搬运数据队列。\n\n" +
                "3. 按设备配置同步方向\n" +
                "为防误操作，首次启动时所有同步项默认【关闭】。点击各项右侧胶囊按钮可循环切换：关闭 / 三星→小米 / 小米→三星 / 双向同步。\n" +
                "例如：小米体脂秤选【小米 → 三星】，Galaxy Watch 选【三星 → 小米】。\n\n" +
                "4. 虚拟手表与测试\n" +
                "可开启小米端虚拟 Galaxy Watch 设备（仅数据源模式，不耗电）。配置好后先点「探测双端通道」，再点「立即执行双向同步」。";

        int theme = pal.dark
                ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        new AlertDialog.Builder(this, theme)
                .setTitle("初次使用引导")
                .setMessage(msg)
                .setPositiveButton("我知道了", (d, w) -> sp.edit().putBoolean("onboarding_done", true).apply())
                .show();
    }

    private void exportLogs() {
        String uiLogs = logView != null && logView.getText() != null ? logView.getText().toString() : "";
        io.execute(() -> {
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String outPath = "/sdcard/Download/SamMiHealthSync_log_" + ts + ".txt";
            StringBuilder sb = new StringBuilder();
            sb.append("=== SamMiHealthSync Debug Log ===\n");
            sb.append("Time: ").append(ts).append("\n");
            sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                    .append(" (").append(Build.DEVICE).append(", SDK ").append(Build.VERSION.SDK_INT).append(")\n");
            sb.append("ModuleActive: ").append(isModuleActive()).append("\n");
            sb.append("RootGranted: ").append(RootShell.isRootGranted()).append("\n");
            sb.append("SHealth: ").append(getVersion(SyncContract.PKG_SHEALTH)).append("\n");
            sb.append("MiHealth: ").append(getVersion(SyncContract.PKG_MIHEALTH)).append("\n");
            sb.append("LookbackDays: ").append(config.lookbackDays)
                    .append(" | AutoSyncMin: ").append(config.autoSyncIntervalMin)
                    .append(" | VirtualWatch: ").append(config.virtualWatchEnabled)
                    .append(" (").append(config.virtualWatchName).append(")\n");
            sb.append("Directions:\n");
            for (SyncContract.SyncCategory c : SyncContract.SyncCategory.values()) {
                sb.append("  ").append(c.key).append("=").append(c.comingSoon ? "COMING_SOON" : config.getDirection(c).name()).append("\n");
            }
            sb.append("\n=== UI Logs ===\n").append(uiLogs).append("\n");

            RootShell.Result lc = RootShell.exec(10, "logcat -d | grep -iE 'SamMiHealthSync|smhs_' | tail -n 120");
            sb.append("\n=== Logcat (SamMiHealthSync) ===\n");
            sb.append(lc.output != null ? lc.output : "(empty)").append("\n");

            String tmpFile = getCacheDir().getAbsolutePath() + "/export_log.txt";
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmpFile)) {
                fos.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable t) {
                appendLog("[导出失败] 写缓存失败: " + t.getMessage());
                return;
            }
            RootShell.Result cp = RootShell.exec(10,
                    "mkdir -p /sdcard/Download",
                    "cp " + RootShell.shellQuote(tmpFile) + " " + RootShell.shellQuote(outPath),
                    "chmod 644 " + RootShell.shellQuote(outPath));
            runOnUiThread(() -> {
                if (cp.ok()) {
                    appendLog("[导出日志] 已保存至: " + outPath);
                    Toast.makeText(this, "日志已导出至 Download 目录", Toast.LENGTH_SHORT).show();
                } else {
                    appendLog("[导出日志] 失败: " + cp.output);
                    Toast.makeText(this, "导出失败，请检查 Root 权限", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void maybeAutoCheckUpdate() {
        SharedPreferences sp = getSharedPreferences("sammihealthsync_prefs", MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long last = sp.getLong("last_update_check_ms", 0L);
        if (now - last >= 12L * 3600L * 1000L) {
            sp.edit().putLong("last_update_check_ms", now).apply();
            checkForUpdates(false);
        }
    }

    private void checkForUpdates(boolean manual) {
        if (updateCheckRunning) return;
        updateCheckRunning = true;
        if (manual) {
            appendLog("[检查更新] 正在查询 GitHub 最新版本...");
            runOnUiThread(() -> { if (updatePill != null) updatePill.setText("检查中..."); });
        }
        String localVer = getVersion(getPackageName());
        if (localVer == null) localVer = "0.2.0";
        final String curVer = localVer;
        Thread t = new Thread(() -> {
            GitHubUpdater.CheckResult res = GitHubUpdater.checkLatest(curVer);
            updateCheckRunning = false;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (res.ok && res.hasUpdate) {
                    if (updatePill != null) {
                        updatePill.setText("新版本 v" + res.latestVersion);
                        updatePill.setBackground(makeRoundedBg(pal.tertiaryContainer, dp(16)));
                        updatePill.setTextColor(pal.onTertiaryContainer);
                    }
                    appendLog("[检查更新] 发现新版本 v" + res.latestVersion + "（当前 v" + res.currentVersion + "）");
                    showUpdateDialog(res);
                } else if (manual) {
                    if (updatePill != null) {
                        updatePill.setText("检查更新");
                        updatePill.setBackground(makeRoundedBg(pal.secondaryContainer, dp(16)));
                        updatePill.setTextColor(pal.onSecondaryContainer);
                    }
                    if (res.ok) {
                        appendLog("[检查更新] 当前已是最新版本 v" + res.currentVersion);
                    } else {
                        appendLog("[检查更新] 失败: " + res.error);
                    }
                    showUpdateDialog(res);
                }
            });
        }, "SMHS-UpdateCheck");
        t.setDaemon(true);
        t.start();
    }

    private void showUpdateDialog(GitHubUpdater.CheckResult res) {
        int theme = pal.dark
                ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        AlertDialog.Builder b = new AlertDialog.Builder(this, theme);
        if (!res.ok) {
            b.setTitle("检查更新失败")
             .setMessage("无法连接到 GitHub Releases 接口：" + res.error + "\n\n可手动前往仓库 Releases 页面查看。")
             .setPositiveButton("打开 Releases", (d, w) -> openUrl(res.htmlUrl))
             .setNegativeButton("关闭", null);
        } else if (res.hasUpdate) {
            StringBuilder msg = new StringBuilder();
            msg.append("当前版本: v").append(res.currentVersion)
               .append("\n最新版本: v").append(res.latestVersion);
            if (!res.notes.isEmpty()) {
                msg.append("\n\n更新内容:\n").append(res.notes);
            }
            b.setTitle("发现新版本")
             .setMessage(msg.toString())
             .setPositiveButton("下载更新", (d, w) -> openUrl(res.downloadUrl))
             .setNeutralButton("查看详情", (d, w) -> openUrl(res.htmlUrl))
             .setNegativeButton("暂不更新", null);
        } else {
            b.setTitle("已是最新版本")
             .setMessage("当前版本 v" + res.currentVersion + " 已是 GitHub 最新版本"
                     + (res.latestVersion.isEmpty() ? "。" : "（Latest: v" + res.latestVersion + "）。"))
             .setPositiveButton("确定", null)
             .setNeutralButton("GitHub Releases", (d, w) -> openUrl(res.htmlUrl));
        }
        b.show();
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开浏览器: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}

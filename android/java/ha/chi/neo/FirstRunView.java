package ha.chi.neo;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 根包内首装与启动引导视图组件（R-93，自 MainActivity 抽离）：
 * 独占首装/快速启动子视图树、来源/模块选择卡片、日志区、可见性切换、速度平滑采样与进度渲染；
 * 不持有安装状态机、pending Intent 或 Activity 生命周期，全部动作经 Callbacks 交回宿主。
 */
final class FirstRunView {
    interface Callbacks {
        void onRetry();
        void onExportDiagnostics();
    }

    /** 纯 JVM 可测下载/解包进度与速度平滑采样器（跨阶段自动重置，指数移动平均）。 */
    static final class ProgressTracker {
        private long lastDone = -1L;
        private long lastTickMs;
        private double speedBytesPerSec;

        record Snapshot(boolean indeterminate, int percent, String line) {}

        synchronized Snapshot sample(long done, long total, long nowMs) {
            if (done < lastDone || lastDone < 0L) {
                speedBytesPerSec = 0.0;
                lastDone = done;
                lastTickMs = nowMs;
            } else if (nowMs - lastTickMs >= 1000L) {
                double v = (done - lastDone) * 1000.0 / (nowMs - lastTickMs);
                speedBytesPerSec = speedBytesPerSec == 0.0 ? v : speedBytesPerSec * 0.7 + v * 0.3;
                lastDone = done;
                lastTickMs = nowMs;
            }
            if (total <= 0L) {
                return new Snapshot(true, 0, formatMb(done));
            }
            int pct = (int) Math.max(0L, Math.min(100L, done * 100L / total));
            StringBuilder txt = new StringBuilder();
            txt.append(formatMb(done)).append(" / ").append(formatMb(total))
                .append(" · ").append(pct).append('%');
            if (speedBytesPerSec > 0.0 && done < total) {
                long eta = (long) ((total - done) / speedBytesPerSec);
                txt.append(" · ").append(formatMb((long) speedBytesPerSec)).append("/s · ")
                    .append(eta >= 60L ? Tr.f("剩约 {0} 分", eta / 60L) : Tr.f("剩约 {0} 秒", eta));
            }
            return new Snapshot(false, pct, txt.toString());
        }

        synchronized void reset() {
            lastDone = -1L;
            lastTickMs = 0L;
            speedBytesPerSec = 0.0;
        }

        static String formatMb(long bytes) {
            return String.format(Locale.ROOT, bytes >= (100L << 20) ? "%.0f MB" : "%.1f MB", bytes / 1048576.0);
        }
    }

    private final Activity act;
    private final FrameLayout root;
    private final LinearLayout setupCol;
    private final ProgressBar bar;
    private final TextView stat;
    private final TextView log;
    private final ScrollView logScroll;
    private final Button retry;
    private final Button stuck;
    private final FirstRunChooserHelper.GhProxyCard failureProxyCard;
    private final LinearLayout chooser;
    private final LinearLayout chooserFoot;
    private final ScrollView chooserScroll;
    private final View splash;
    private final TextView splashStat;
    private final ProgressTracker tracker = new ProgressTracker();
    private volatile boolean detached;

    /** quick = 平时启动：先只露出居中的标识，安装页整套控件照样建好、藏着，需要时 expandSetup() 换上来 */
    FirstRunView(Activity act, boolean quick, boolean dark, Callbacks callbacks) {
        this.act = act;
        int accent = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "accent");
        int bg = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "bg");
        int fg = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "fg");
        int dim = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "dim");
        int line = ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "line");

        root = new FrameLayout(act);
        root.setBackgroundColor(bg);

        setupCol = new LinearLayout(act);
        setupCol.setOrientation(LinearLayout.VERTICAL);
        setupCol.setPadding(dp(20), dp(40), dp(20), dp(20));

        // 标题行：标识（一直在扫，表示还在忙）+ HachiNeo
        LinearLayout head = new LinearLayout(act);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(12));
        head.addView(new Mark(act, fg, Mark.dotColor(act, dark)), new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView title = new TextView(act);
        title.setText(AppConfig.APP_LABEL);
        title.setTextSize(24);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPaddingRelative(dp(12), 0, 0, 0);
        title.setTextColor(fg);
        head.addView(title);
        setupCol.addView(head);

        bar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setProgressTintList(ColorStateList.valueOf(accent));
        bar.setIndeterminateTintList(ColorStateList.valueOf(accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(line));
        setupCol.addView(bar, new LinearLayout.LayoutParams(-1, dp(8)));

        stat = new TextView(act);
        stat.setTextColor(fg);
        stat.setTextSize(12.5f);
        stat.setPadding(0, dp(6), 0, dp(10));
        stat.setTypeface(Typeface.MONOSPACE);
        setupCol.addView(stat);

        log = new TextView(act);
        log.setTextColor(dim);   // 原始输出压暗一档，进度和结论靠上面那行
        log.setTextSize(11.5f);
        log.setLineSpacing(0, 1.15f);
        log.setTypeface(Typeface.MONOSPACE);
        logScroll = new ScrollView(act);
        logScroll.addView(log);
        setupCol.addView(logScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        retry = new Button(act);
        retry.setText(Tr.t("重试"));
        retry.setVisibility(View.GONE);

        // 「我卡住了」：界面还没起来时（安装就失败了）也能把诊断包发出去
        stuck = new Button(act);
        stuck.setText(Tr.t("导出诊断包"));
        stuck.setVisibility(View.GONE);

        failureProxyCard = FirstRunChooserHelper.buildGhProxyCard(act, act.getFilesDir(), dark);
        failureProxyCard.root.setVisibility(View.GONE);

        retry.setOnClickListener(v -> {
            if (detached) return;
            failureProxyCard.root.setVisibility(View.GONE);
            retry.setVisibility(View.GONE);
            stuck.setVisibility(View.GONE);
            tracker.reset();
            appendLog(Tr.t("— 重试 —"));
            if (callbacks != null) callbacks.onRetry();
        });
        stuck.setOnClickListener(v -> {
            if (!detached && callbacks != null) callbacks.onExportDiagnostics();
        });

        chooser = new LinearLayout(act);
        chooser.setOrientation(LinearLayout.VERTICAL);
        chooser.setVisibility(View.GONE);
        // 选项放 ScrollView 并占满剩余高度（权重 1，选的时候日志区收起）；「开始安装」钉在下面的 chooserFoot，不进滚动区。
        chooserScroll = new ScrollView(act);
        chooserScroll.addView(chooser);
        chooserScroll.setVisibility(View.GONE);
        setupCol.addView(chooserScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        chooserFoot = new LinearLayout(act);
        chooserFoot.setOrientation(LinearLayout.VERTICAL);
        chooserFoot.setPadding(0, dp(8), 0, 0);
        chooserFoot.setVisibility(View.GONE);
        setupCol.addView(chooserFoot, new LinearLayout.LayoutParams(-1, -2));

        // 两个按钮竖排、各自占满一行：长译文（德俄语等）横排时会把「导出诊断包」挤出屏幕
        LinearLayout acts = new LinearLayout(act);
        acts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams proxyLp = new LinearLayout.LayoutParams(-1, -2);
        proxyLp.topMargin = dp(6);
        proxyLp.bottomMargin = dp(8);
        acts.addView(failureProxyCard.root, proxyLp);
        acts.addView(retry, new LinearLayout.LayoutParams(-1, -2));
        acts.addView(stuck, new LinearLayout.LayoutParams(-1, -2));
        setupCol.addView(acts, new LinearLayout.LayoutParams(-1, -2));
        root.addView(setupCol);

        if (quick) {
            setupCol.setVisibility(View.GONE);
            LinearLayout sp = new LinearLayout(act);
            sp.setOrientation(LinearLayout.VERTICAL);
            sp.setGravity(Gravity.CENTER);
            Mark splashMark = new Mark(act, fg, Mark.dotColor(act, dark));
            sp.addView(splashMark, new LinearLayout.LayoutParams(dp(88), dp(88)));
            TextView spStat = new TextView(act);
            spStat.setTextColor(ha.chi.neo.ui.theme.UiPaletteCompat.pal(act, dark, "hint"));
            spStat.setTextSize(12.5f);
            spStat.setGravity(Gravity.CENTER);
            spStat.setSingleLine(false);
            spStat.setMaxLines(2);       // 下载地址 / 长路径给两行，超出再省略
            spStat.setEllipsize(TextUtils.TruncateAt.END);
            spStat.setPadding(dp(24), dp(22), dp(24), 0);
            spStat.setOnClickListener(v -> expandSetup());   // 点一下直接看完整安装页和日志
            sp.addView(spStat, new LinearLayout.LayoutParams(-1, -2));
            root.addView(sp, new FrameLayout.LayoutParams(-1, -1));
            this.splash = sp;
            this.splashStat = spStat;
        } else {
            this.splash = null;
            this.splashStat = null;
        }
    }

    FrameLayout rootView() { return root; }

    void requestApplyInsets() {
        if (!detached) root.requestApplyInsets();
    }

    void detach() {
        detached = true;
    }

    boolean isDetached() {
        return detached;
    }

    /** 平时启动途中碰上要看细节的事（出错、要下载、要选来源）：收起居中标识，换回完整的安装页 */
    void expandSetup() {
        if (detached || splash == null || splash.getVisibility() != View.VISIBLE) return;
        splash.setVisibility(View.GONE);
        setupCol.setVisibility(View.VISIBLE);
    }

    /** 选项和日志区二选一占剩余高度；选完回到日志 */
    void showChooser(boolean on) {
        if (detached) return;
        if (on) {
            expandSetup();
            failureProxyCard.root.setVisibility(View.GONE);
        }
        chooser.setVisibility(on ? View.VISIBLE : View.GONE);
        chooserScroll.setVisibility(on ? View.VISIBLE : View.GONE);
        chooserFoot.setVisibility(on && chooserFoot.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        logScroll.setVisibility(on ? View.GONE : View.VISIBLE);
        if (on) chooserScroll.scrollTo(0, 0);
    }

    void showFailureActions(boolean showRetry, boolean showStuck) {
        if (detached) return;
        expandSetup();
        if (showRetry) {
            failureProxyCard.syncFromDisk();
            failureProxyCard.root.setVisibility(View.VISIBLE);
            retry.setVisibility(View.VISIBLE);
        }
        if (showStuck) stuck.setVisibility(View.VISIBLE);
    }

    void appendLog(String m) {
        if (detached || m == null) return;
        if (splashStat != null) splashStat.setText(m);
        if (m.startsWith("✗")) expandSetup();
        log.append(m + "\n");
        if (log.getLineCount() > 400) {
            CharSequence text = log.getText();
            log.setText(text.subSequence(text.length() / 2, text.length()));
        }
        logScroll.post(() -> {
            if (!detached) logScroll.fullScroll(View.FOCUS_DOWN);
        });
    }

    ProgressTracker.Snapshot sampleProgress(long done, long total) {
        return tracker.sample(done, total, System.currentTimeMillis());
    }

    void applyProgress(ProgressTracker.Snapshot snap) {
        if (detached || snap == null) return;
        expandSetup();
        if (snap.indeterminate()) {
            bar.setIndeterminate(true);
        } else {
            bar.setIndeterminate(false);
            bar.setProgress(snap.percent());
        }
        stat.setText(snap.line());
    }

    /** 在安装页上摆出「开发工具包从哪装」卡片，单次点击后隐藏选择区并回调选中项。 */
    void showSourceChooser(
        org.json.JSONObject pin, File partFile, String lastSrc, boolean dark, Consumer<String> onSelected
    ) {
        if (detached) return;
        FirstRunChooserHelper.populateSourceChooser(
            act, chooser, chooserFoot, pin, partFile, lastSrc, dark,
            () -> detached, () -> showChooser(false), onSelected
        );
        showChooser(true);
    }

    /** 在安装页上摆出「Codex CLI 从哪装」卡片（在线下载 / 本地离线包），单次点击后回调选中项。 */
    void showCodexSourceChooser(
        long resumableBytes, String lastSrc, boolean dark, Consumer<String> onSelected
    ) {
        if (detached) return;
        FirstRunChooserHelper.populateCodexSourceChooser(
            act, chooser, chooserFoot, resumableBytes, lastSrc, dark,
            () -> detached, () -> showChooser(false), onSelected
        );
        showChooser(true);
    }

    /** 首装模块预设与勾选表：三档预设 + 姐妹应用省空间推荐 + 自定义模块复选，单次点击「开始安装」回调选中模块。 */
    void showModuleChooser(
        org.json.JSONObject mj, Set<String> initialSelected, boolean dark, Consumer<List<String>> onConfirm
    ) {
        if (detached || mj == null || mj.optJSONArray("modules") == null) return;
        FirstRunChooserHelper.populateModuleChooser(
            act, chooser, chooserFoot, mj, initialSelected, dark,
            () -> detached, () -> showChooser(false), onConfirm
        );
        showChooser(true);
    }

    private int dp(int v) {
        return Math.round(act.getResources().getDisplayMetrics().density * v);
    }
}

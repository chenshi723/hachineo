package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.DevkitActionPolicy;
import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** 「更新」分类页辅助模块：版本条目视图构建、进度条视图、弹窗文案与控件样式工具。 */
final class UpdateSettingsHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    static final class DevkitButtons {
        TextView primary;
        TextView secondary;
    }

    interface ItemRowCallbacks {
        void onDevkitPlannedAction(SettingsOpsModels.UpdateItem it, DevkitActionPolicy.SlotKind kind, TextView btn);
        void onPrimaryItemAction(SettingsOpsModels.UpdateItem it, String insVer, TextView btn);
        void onPickLocalDevkit();
        void onPickLocalCodex();
        void onOpenCliVersions();
        void onUninstallItem(String itemId);
    }

    private UpdateSettingsHelper() {}

    static View buildItemRow(
            Context c,
            NativeTheme theme,
            SettingsOpsModels.UpdateStatus st,
            SettingsOpsModels.UpdateItem it,
            DevkitActionPolicy.ActionController dkActions,
            DevkitButtons dkBtnsOut,
            ItemRowCallbacks cb) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, theme.dp(10), 0, theme.dp(10));

        LinearLayout head = new LinearLayout(c);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout left = new LinearLayout(c);
        left.setOrientation(LinearLayout.VERTICAL);

        TextView nameTv = CliVersionsDialog.makeTv(c, theme, 14.5f, true, theme.fg);
        nameTv.setText(it.name());
        left.addView(nameTv, new LinearLayout.LayoutParams(MP, WC));

        String ver = (it.current().isEmpty() ? "?" : it.current())
            + (!it.latest().isEmpty() && !it.latest().equals(it.current()) && !"uptodate".equals(it.state())
                ? " → " + it.latest() : "");
        TextView verTv = CliVersionsDialog.makeTv(c, theme, 12f, false, theme.fgMuted);
        verTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        verTv.setText(ver);
        left.addView(verTv, CliVersionsDialog.lp(MP, WC, 0, theme.dp(2), 0, 0));
        head.addView(left, new LinearLayout.LayoutParams(0, WC, 1f));
        PageShellKit.StatusPill pill = new PageShellKit.StatusPill(
            c, theme, DevkitActionPolicy.statePillKind(it.state()),
            NativeTheme.t(DevkitActionPolicy.stateLabelKey(it.state())), it.isBusy());
        head.addView(pill, CliVersionsDialog.lp(WC, WC, theme.dp(8), 0, 0, 0));
        box.addView(head, new LinearLayout.LayoutParams(MP, WC));

        if (it.isBusy()) {
            ProgressStripView bar = new ProgressStripView(c);
            bar.configure(theme, it.progressPct());
            box.addView(bar, CliVersionsDialog.lp(MP, theme.dp(5), 0, theme.dp(7), 0, 0));
        }

        String detail = DevkitActionPolicy.stageDetail(it);
        if (!detail.isEmpty()) {
            boolean isErrState = "error".equals(it.state()) || "damaged".equals(it.state()) || "missing".equals(it.state());
            TextView dTv = CliVersionsDialog.makeTv(c, theme, 12f, false, isErrState ? theme.errColor : theme.fgMuted);
            dTv.setLineSpacing(theme.dpF(2f), 1f);
            dTv.setText(detail);
            box.addView(dTv, CliVersionsDialog.lp(MP, WC, 0, theme.dp(4), 0, 0));
        }

        FlowRow acts = new FlowRow(c, theme.dp(8), theme.dp(6));
        boolean isDk = "devkit".equals(it.id());
        boolean isCli = it.isCli();
        boolean busy = it.isBusy();
        if (isDk) {
            DevkitActionPolicy.ActionPlan plan = dkActions.planFor(it, st.verify());
            if (plan.hasPrimary()) {
                TextView pBtn = addActBtn(acts, c, theme, NativeTheme.t(plan.primaryLabelKey()), "primary",
                    () -> cb.onDevkitPlannedAction(it, plan.primaryKind(), dkBtnsOut.primary));
                dkBtnsOut.primary = pBtn;
                setBtnEnabled(pBtn, plan.primaryEnabled());
            }
            if (plan.hasSecondary()) {
                TextView sBtn = addActBtn(acts, c, theme, NativeTheme.t(plan.secondaryLabelKey()), "ghost",
                    () -> cb.onDevkitPlannedAction(it, plan.secondaryKind(), dkBtnsOut.secondary));
                dkBtnsOut.secondary = sBtn;
                setBtnEnabled(sBtn, plan.secondaryEnabled());
            }
        } else {
            String pKey = DevkitActionPolicy.primaryActionLabelKey(it);
            if (!pKey.isEmpty()) {
                String insVer = isCli ? st.resolvedCliInstallVersion() : "";
                final TextView[] ref = new TextView[1];
                ref[0] = addActBtn(acts, c, theme, NativeTheme.t(pKey), "primary",
                    () -> cb.onPrimaryItemAction(it, insVer, ref[0]));
            }
        }
        if (isDk && !busy) {
            addActBtn(acts, c, theme, NativeTheme.t("本地文件…"), "ghost", cb::onPickLocalDevkit);
        }
        if (isCli && NativeTheme.isCodex() && !busy) {
            addActBtn(acts, c, theme, NativeTheme.t("本地文件…"), "ghost", cb::onPickLocalCodex);
        }
        if (isCli && !busy && !NativeTheme.isCodex()) {
            addActBtn(acts, c, theme, NativeTheme.t("版本…"), "ghost", cb::onOpenCliVersions);
        }
        if (DevkitActionPolicy.shouldShowCodexReinstall(it, NativeTheme.isCodex())) {
            final TextView[] ref = new TextView[1];
            ref[0] = addActBtn(acts, c, theme, NativeTheme.t("重新安装"), "ghost",
                () -> cb.onPrimaryItemAction(it, "", ref[0]));
        }
        if ((isDk || isCli) && !it.current().isEmpty() && !busy) {
            addActBtn(acts, c, theme, UiCopy.uninstall(), "danger", () -> cb.onUninstallItem(it.id()));
        }
        if (acts.getChildCount() > 0) {
            acts.setPadding(0, theme.dp(8), 0, 0);
            box.addView(acts, new LinearLayout.LayoutParams(MP, WC));
        }
        return box;
    }

    static String autoRowDescription() {
        return NativeTheme.isCodex()
            ? NativeTheme.t("Codex CLI 静默更新；新版应用下载后提示安装（有 Shizuku 时空闲自动装）；工具包仅在 Wi‑Fi 预下载，下次启动安装。")
            : NativeTheme.t("Antigravity CLI 静默更新；新版应用下载后提示安装（有 Shizuku 时空闲自动装）；工具包仅在 Wi‑Fi 预下载，下次启动安装。");
    }

    static void applyLastCheckView(TextView lastCheckView, NativeTheme theme, SettingsOpsModels.UpdateStatus st) {
        if (st.checking()) {
            lastCheckView.setText(NativeTheme.t("检查中…"));
            lastCheckView.setTextColor(theme.fgMuted);
        } else if (!st.error().isEmpty()) {
            lastCheckView.setText("✗ " + st.error());
            lastCheckView.setTextColor(theme.errColor);
        } else if (st.lastCheck() > 0L) {
            String ts = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, appLocale())
                .format(new Date(st.lastCheck()));
            lastCheckView.setText(NativeTheme.f("上次检查：{0}", ts));
            lastCheckView.setTextColor(theme.fgMuted);
        } else {
            lastCheckView.setText(NativeTheme.t("还没检查过"));
            lastCheckView.setTextColor(theme.fgMuted);
        }
    }

    static String flavorDescription(SettingsOpsModels.UpdateStatus st) {
        StringBuilder desc = new StringBuilder(NativeTheme.f("现在装的是 targetSdk {0}", st.flavor()));
        if (!st.wantFlavor().isEmpty() && !st.wantFlavor().equals(st.flavor())) {
            desc.append(" · ").append(NativeTheme.f("下次更新换成 targetSdk {0}", st.wantFlavor()));
        }
        if (st.isOnly36()) {
            desc.append(" · ").append(NativeTheme.t("系统已不让装 targetSdk 28，只能用 36"));
        }
        desc.append('\n').append(NativeTheme.t("默认 targetSdk 28 兼容性最佳；新机型拒装时自动切换 targetSdk 36，覆盖安装不丢数据。"));
        return desc.toString();
    }

    static String channelPinLabel(SettingsOpsModels.UpdateStatus st) {
        return (st != null && "pinned".equals(st.channel()) && !st.pin().isEmpty())
            ? NativeTheme.f("固定 {0}", st.pin())
            : NativeTheme.t("固定版本…");
    }

    static String repairDevkitBody() {
        return NativeTheme.t("修复开发工具包？\n\n会重新下载当前这一版你装着的部分（断点续传）并重装，装的时候暂停服务 1–2 分钟。\n你用 pip / npm -g 装进工具包的东西会被保留。");
    }

    static String updateDevkitBody() {
        return NativeTheme.t("更新开发工具包？\n\n要下多少见这一项旁边标的大小（断点续传），装的时候会暂停服务 1–2 分钟。\n你用 pip / npm -g 装进工具包的东西会被保留。");
    }

    static String localDevkitBody() {
        return NativeTheme.isCodex()
            ? NativeTheme.t("从本地文件安装开发工具包？\n\n选一个已发布的开发工具包压缩包（.tar.gz 或 .tar），可在 GitHub 发布页下载。装之前会核对它是不是已发布的版本；装的时候暂停服务 1–2 分钟。\n你用 pip / npm -g 装进工具包的东西会被保留。")
            : NativeTheme.t("从本地文件安装开发工具包？\n\n选一个 devkit-ha.chi.neo.tar.gz（或 .tar），可以在 GitHub 发布页或 hachineo.net 下载。装之前会核对它是不是已发布的版本；装的时候暂停服务 1–2 分钟。\n你用 pip / npm -g 装进工具包的东西会被保留。");
    }

    static String localCodexBody() {
        return NativeTheme.t("从本地文件安装 Codex CLI？\n\n选一个官方 Codex 离线包（.zip，内含 manifest.json 与 .zst 程序包）。装之前会完整核验官方 Ed25519 签名与双 SHA-256 校验和；装好后下一轮对话生效，不会打断当前会话。");
    }

    static String uninstallBody(String itemId) {
        if ("devkit".equals(itemId)) {
            return NativeTheme.t("卸载开发工具包？\n\n会删掉整个工具包，连同装在里面的组件、加装的模块、你用 pip / npm -g / pkg 装的东西，然后回到首次安装，重新选下载来源和模块。\n\n会话、工作区、登录和设置都保留。正在跑的终端会被关掉。");
        }
        return NativeTheme.isCodex()
            ? NativeTheme.t("卸载 Codex CLI？\n\n删掉已下载的 Codex 程序，之后不会自动装回。要用时在这里点「安装」重新下载。\n\n登录、会话和设置都保留；没装的时候发消息会提示先安装。")
            : NativeTheme.t("卸载 Antigravity CLI (agy)？\n\n删掉已下载的 agy 程序，之后不会自动装回。要用时在这里点「安装」重新下载。\n\n登录、会话和设置都保留；没装的时候发消息会提示先安装。");
    }

    static String switchFlavorBody(String val) {
        return NativeTheme.f("换成 targetSdk {0} 的安装包？\n\n会下载同一版本的另一套安装包（约 14 MB）覆盖安装，对话、设置、工具包都保留。安装时应用会重启一次。", val);
    }

    static void syncPrefsDividers(FormControlsKit.SettingRow[] prefRows, View[] prefDividers) {
        boolean anyPrev = prefRows[0].getVisibility() == View.VISIBLE;
        for (int i = 1; i < prefRows.length; i++) {
            boolean cur = prefRows[i].getVisibility() == View.VISIBLE;
            prefDividers[i - 1].setVisibility(anyPrev && cur ? View.VISIBLE : View.GONE);
            if (cur) anyPrev = true;
        }
    }

    static FormControlsKit.SegmentedBar makeSeg(Context ctx, NativeTheme theme, Consumer<String> cb) {
        FormControlsKit.SegmentedBar s = new FormControlsKit.SegmentedBar(ctx, theme);
        s.setOnSelect(cb);
        return s;
    }

    static FormControlsKit.ToggleSwitch makeToggle(Context ctx, NativeTheme theme, Consumer<Boolean> cb) {
        FormControlsKit.ToggleSwitch s = new FormControlsKit.ToggleSwitch(ctx, theme);
        s.setOnCheckedChange(cb);
        return s;
    }

    static FormControlsKit.SettingRow makePrefRow(Context ctx, NativeTheme theme, View ctrl, boolean clamp) {
        FormControlsKit.SettingRow r = new FormControlsKit.SettingRow(ctx, theme, "", "", ctrl);
        if (clamp) r.setClampDescription(true);
        return r;
    }

    static TextView addActBtn(FlowRow bar, Context ctx, NativeTheme theme, String lbl, String var, Runnable cb) {
        TextView b = PageShellKit.StyledButton.makeButton(ctx, theme, lbl, var, true, cb);
        bar.addView(b, new ViewGroup.LayoutParams(WC, WC));
        return b;
    }

    static TextView smBtn(Context ctx, NativeTheme theme, String var, Runnable cb) {
        return PageShellKit.StyledButton.makeButton(ctx, theme, "", var, true, cb);
    }

    static String opMsg(SettingsOpsClient.OpResult r) {
        return r.ok() ? (r.message().isEmpty() ? NativeTheme.t("开始") : r.message()) : errOr(r.error(), "失败");
    }

    static String errOr(String err, String key) {
        return (err == null || err.isEmpty()) ? NativeTheme.t(key) : err;
    }

    static void setBtnEnabled(TextView btn, boolean en) {
        btn.setEnabled(en);
        btn.setAlpha(en ? 1f : 0.45f);
    }

    static ExecutorService daemonIo(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread th = new Thread(r, name);
            th.setDaemon(true);
            return th;
        });
    }

    static Locale appLocale() {
        String c = NativeHostBridge.lang();
        Locale l = (c == null || c.isEmpty()) ? null : Locale.forLanguageTag(c);
        return (l == null || l.getLanguage().isEmpty()) ? Locale.getDefault() : l;
    }

    static final class ProgressStripView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int trackColor, fillColor;
        private float frac, radiusPx;

        ProgressStripView(Context ctx) {
            super(ctx);
            paint.setStyle(Paint.Style.FILL);
        }

        void configure(NativeTheme t, int pct) {
            trackColor = t.tokens.bg3;
            fillColor = t.accent;
            radiusPx = t.dpF(3f);
            frac = pct >= 0 ? Math.max(0.04f, Math.min(1f, pct / 100f)) : 0.35f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;
            paint.setColor(trackColor);
            c.drawRoundRect(0f, 0f, w, h, radiusPx, radiusPx, paint);
            paint.setColor(fillColor);
            c.drawRoundRect(0f, 0f, w * frac, h, radiusPx, radiusPx, paint);
        }
    }
}

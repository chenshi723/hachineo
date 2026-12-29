package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 扩展页「模块 / 可选组件 / GitHub 认证」卡片与列表行视图构建（从 ExtModulesComponentsSection 拆分）。 */
final class ExtModulesCompViews {
    private static final int MP = ExtPageHelper.MP;
    private static final int WC = ExtPageHelper.WC;

    interface ModRowActions {
        void onInstall(ExtCoreModels.ModuleItem m, List<ExtCoreModels.ModuleItem> chain);
        void onCancel(String id);
        void onToggleOff(String id, boolean isOff);
        void onRemove(ExtCoreModels.ModuleItem m);
        void onToggleExpand(String id, LinearLayout moreView);
    }

    interface CompCardActions {
        void onInlineGhBoxCreated(LinearLayout box);
        void onOpenHomepage(String url);
        void onInstall(ExtCoreModels.ComponentItem c, String name);
        void onCancel(String id);
        void onToggleOff(String id, boolean isOff);
        void onRemove(ExtCoreModels.ComponentItem c, String name);
        void onCheckUpdates();
        void onToggleExpand(String id, LinearLayout moreView);
    }

    interface GhActions {
        void onCopyCode(String code);
        void onCopyAndOpen(String code, String url);
        void onAction(String action, String user);
        void onConfirmLogout(String login);
    }

    private ExtModulesCompViews() {}

    static View buildModRow(
        Context ctx,
        NativeTheme t,
        ExtCoreModels.ModuleItem m,
        List<ExtCoreModels.ModuleItem> all,
        Map<String, ExtCoreModels.ModuleItem> byId,
        String snapshot,
        Set<String> modOff,
        boolean canToggleOff,
        Set<String> modBusy,
        Set<String> modExpanded,
        boolean zh,
        ModRowActions actions
    ) {
        LinearLayout row = ExtPageHelper.vBox(ctx);
        row.setPadding(0, t.dp(11), 0, t.dp(11));
        LinearLayout top = ExtPageHelper.hBox(ctx);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout left = ExtPageHelper.vBox(ctx);
        ExtPageHelper.WrapRow titleRow = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(4));
        titleRow.addView(ExtPageHelper.tv(ctx, t, 14.5f, true, t.fg, m.displayLabel(zh)));
        if (m.required()) {
            titleRow.addView(new PageShellKit.StatusPill(ctx, t, "neutral", NativeTheme.t("必装"), false));
        } else if ("shared".equals(m.kind())) {
            titleRow.addView(new PageShellKit.StatusPill(ctx, t, "neutral", NativeTheme.t("共享运行库"), false));
        } else if ("ok".equals(m.state()) && modOff.contains(m.id())) {
            titleRow.addView(new PageShellKit.StatusPill(ctx, t, "warn", NativeTheme.t("已停用"), false));
        }
        left.addView(titleRow, new LinearLayout.LayoutParams(MP, WC));
        if (!m.keyCmds().isEmpty()) {
            TextView sub = ExtPageHelper.addLine(left, t, 12f, t.tokens.fg3Decor, String.join(" ", m.keyCmds()), 2);
            sub.setTypeface(t.monoTypeface);
            sub.setMaxLines(1);
            sub.setEllipsize(TextUtils.TruncateAt.END);
        }
        top.addView(left, new LinearLayout.LayoutParams(0, WC, 1f));
        List<ExtCoreModels.ModuleItem> chain = ("absent".equals(m.state()) || "error".equals(m.state()))
            ? ExtCoreModels.resolveInstallChain(all, m.id()) : List.of();
        long showBytes = "ok".equals(m.state())
            ? m.installed() : (chain.isEmpty() ? m.download() : ExtCoreModels.chainDownloadBytes(chain));
        TextView sz = ExtPageHelper.tv(ctx, t, 12f, false, t.tokens.fg3Decor, ExtCoreModels.formatMb(showBytes));
        sz.setTypeface(t.monoTypeface);
        sz.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        top.addView(sz, ExtPageHelper.llp(WC, WC, t.dp(8), 0, 0, 0));
        row.addView(top, new LinearLayout.LayoutParams(MP, WC));

        ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
        boolean dis = modBusy.contains(m.id());
        String st = ExtModulesCompHelper.modStateLabel(m.state());
        if (m.required() || "shared".equals(m.kind())) {
            acts.addView(new PageShellKit.StatusPill(
                ctx, t, "ok".equals(m.state()) ? "ok" : "neutral",
                "ok".equals(m.state()) ? NativeTheme.t("已装") : st, true));
        } else if ("absent".equals(m.state()) || "error".equals(m.state())) {
            if ("error".equals(m.state())) acts.addView(new PageShellKit.StatusPill(ctx, t, "err", st, true));
            ExtPageHelper.addActBtn(
                acts, ctx, t, "error".equals(m.state()) ? UiCopy.retry() : UiCopy.install(),
                "primary", !dis, () -> actions.onInstall(m, chain));
        } else if (m.isBusy()) {
            acts.addView(new PageShellKit.StatusPill(ctx, t, "warn", st, true));
            if ("downloading".equals(m.state()) || "verifying".equals(m.state())) {
                ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.cancel(), "ghost", !dis, () -> actions.onCancel(m.id()));
            }
        } else if ("ok".equals(m.state())) {
            boolean isOff = modOff.contains(m.id());
            ExtPageHelper.addActBtn(
                acts, ctx, t, isOff ? UiCopy.enable() : UiCopy.disable(),
                "ghost", !dis && canToggleOff, () -> actions.onToggleOff(m.id(), isOff));
            ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.uninstall(), "ghost", !dis, () -> actions.onRemove(m));
        }
        row.addView(acts, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));

        if (m.progress() != null && m.progress().total() > 0L) {
            ExtCoreModels.ModProgress pr = m.progress();
            PageShellKit.BarStrip bar = new PageShellKit.BarStrip(ctx);
            bar.cfg((float) pr.done() / Math.max(1L, pr.total()), 0f, t.divider, t.accent, 0, t.dpF(2f));
            row.addView(bar, ExtPageHelper.llp(MP, t.dp(4), 0, t.dp(6), 0, 0));
            String cur = (!pr.current().isEmpty() && !pr.current().equals(m.id()))
                ? ((byId.containsKey(pr.current()) ? byId.get(pr.current()).displayLabel(zh) : pr.current()) + " · ")
                : "";
            String via = pr.via().isEmpty() ? "" : (" · " + NativeTheme.f("来自 {0}", pr.via()));
            ExtPageHelper.addLine(
                row, t, 11.5f, t.tokens.fg3Decor,
                cur + ExtCoreModels.formatMb(pr.done()) + " / " + ExtCoreModels.formatMb(pr.total()) + via, 3);
        }
        if (!m.error().isEmpty()) ExtPageHelper.addLine(row, t, 12f, t.errColor, m.error(), 4);

        LinearLayout more = buildModDetail(ctx, t, m, all, byId, snapshot, zh);
        more.setVisibility(modExpanded.contains(m.id()) ? View.VISIBLE : View.GONE);
        row.addView(more, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));
        row.setClickable(true);
        row.setOnClickListener(v -> actions.onToggleExpand(m.id(), more));
        return row;
    }

    private static LinearLayout buildModDetail(
        Context ctx, NativeTheme t, ExtCoreModels.ModuleItem m,
        List<ExtCoreModels.ModuleItem> all, Map<String, ExtCoreModels.ModuleItem> byId,
        String snapshot, boolean zh
    ) {
        LinearLayout d = ExtPageHelper.vBox(ctx);
        String desc = m.desc().pick(zh);
        if (!desc.isEmpty()) ExtPageHelper.addLine(d, t, 12.5f, t.fgSub, desc, 0);
        if (!m.uses().isEmpty()) {
            List<String> ul = ExtModulesCompHelper.collectModUseLabels(m.uses());
            ExtPageHelper.addLine(d, t, 12f, t.tokens.fg3Decor, NativeTheme.f("App 里用到它的：{0}", ExtPageHelper.joinList(ul)), 3);
        }
        List<String> deps = ExtModulesCompHelper.collectModDepLabels(m.deps(), byId, zh);
        if (!deps.isEmpty()) {
            ExtPageHelper.addLine(d, t, 12f, t.tokens.fg3Decor, NativeTheme.f("依赖：{0}", ExtPageHelper.joinList(deps)), 3);
        }
        if ("shared".equals(m.kind()) && !m.users().isEmpty()) {
            List<String> us = ExtModulesCompHelper.collectModUserLabels(m.users(), byId, zh);
            ExtPageHelper.addLine(d, t, 12f, t.tokens.fg3Decor, NativeTheme.f("给这些模块用：{0}", ExtPageHelper.joinList(us)), 3);
        }
        List<String> used = ExtCoreModels.resolveModUsedByLabels(m, all, zh);
        if (!used.isEmpty()) {
            ExtPageHelper.addLine(d, t, 12f, t.tokens.fg3Decor, NativeTheme.f("正在用它的：{0}", ExtPageHelper.joinList(used)), 3);
        }
        String meta = "ok".equals(m.state())
            ? NativeTheme.f("占用 {0}", ExtCoreModels.formatMb(m.installed()))
            : NativeTheme.f("下载约 {0}，装好后约 {1}", ExtCoreModels.formatMb(m.download()), ExtCoreModels.formatMb(m.installed()));
        ExtPageHelper.addLine(
            d, t, 12f, t.tokens.fg3Decor,
            meta + " · " + NativeTheme.f("{0} 个命令、{1} 个包", m.commands().size(), m.packages().size()), 3);
        if (!m.commands().isEmpty()) {
            ExtPageHelper.addLine(d, t, 11.5f, t.tokens.fg3Decor, NativeTheme.t("主要命令：") + " " + String.join(" ", m.commands()), 3)
                .setTypeface(t.monoTypeface);
        }
        if (!snapshot.isEmpty()) {
            ExtPageHelper.addLine(d, t, 11.5f, t.tokens.fg3Decor, NativeTheme.f("来源：Termux 官方仓库 · 快照 {0}", snapshot), 3);
        }
        return d;
    }

    static View buildCompCard(
        Context ctx,
        NativeTheme t,
        ExtCoreModels.ComponentItem c,
        String st,
        Set<String> compOff,
        boolean canToggleOff,
        Set<String> compBusy,
        Set<String> compRemoving,
        Set<String> compExpanded,
        boolean zh,
        CompCardActions actions
    ) {
        boolean unsup = !c.unsupported().isEmpty();
        String name = c.name().pick(zh);
        if (name.isEmpty()) name = c.id();
        LinearLayout card = ExtPageHelper.vBox(ctx);
        PageShellKit.applyCardChrome(card, t, new GradientDrawable(), 12, 12);
        card.setAlpha(unsup && !"ok".equals(st) && !"removing".equals(st) ? 0.55f : 1f);

        LinearLayout top = ExtPageHelper.hBox(ctx);
        top.setGravity(Gravity.TOP);
        FrameLayout icoBox = new FrameLayout(ctx);
        GradientDrawable icoBg = new GradientDrawable();
        int tone = ExtModulesCompHelper.catColor(c.effectiveCategory());
        icoBg.setColor(SkinPageMetrics.sectionIconBgColor(t.tokens, tone));
        icoBg.setCornerRadius(t.dpF(SkinPageMetrics.sectionIconCornerDp(t.tokens.rules)));
        icoBox.setBackground(icoBg);
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(iv, ExtModulesCompHelper.catIcon(c.effectiveCategory()), tone);
        icoBox.addView(iv, new FrameLayout.LayoutParams(t.dp(18), t.dp(18), Gravity.CENTER));
        top.addView(icoBox, ExtPageHelper.llp(t.dp(34), t.dp(34), 0, 0, t.dp(10), 0));

        LinearLayout mid = ExtPageHelper.vBox(ctx);
        mid.addView(ExtPageHelper.tv(ctx, t, 14.5f, true, t.fg, name));
        String ver = c.versionDisplay();
        boolean instReady = "ok".equals(st) || "update".equals(st);
        String sz = ExtCoreModels.formatMb(instReady ? c.installed() : c.bytes());
        ExtPageHelper.addLine(mid, t, 11.5f, t.tokens.fg3Decor, ver.isEmpty() ? sz : (ver + " · " + sz), 2)
            .setTypeface(t.monoTypeface);
        top.addView(mid, new LinearLayout.LayoutParams(0, WC, 1f));
        if (c.verified()) {
            ImageView sh = new ImageView(ctx);
            sh.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(sh, "ic_shield_check", t.okColor);
            top.addView(sh, ExtPageHelper.llp(t.dp(18), t.dp(18), t.dp(6), 0, 0, 0));
        }
        card.addView(top, new LinearLayout.LayoutParams(MP, WC));

        if (!c.error().isEmpty()) ExtPageHelper.addLine(card, t, 12f, t.errColor, c.error(), 6);
        List<ExtCoreModels.CompDep> miss = c.missingRequires();
        if (!miss.isEmpty() && !"ok".equals(st)) {
            List<String> mn = ExtModulesCompHelper.collectCompDepNames(miss, zh);
            ExtPageHelper.addLine(card, t, 12f, t.warnColor, NativeTheme.f("要先装：{0}", ExtPageHelper.joinList(mn)), 4);
        }
        if (c.progress() != null && c.progress().total() > 0L && !"removing".equals(st)) {
            ExtCoreModels.CompProgress pr = c.progress();
            PageShellKit.BarStrip bar = new PageShellKit.BarStrip(ctx);
            bar.cfg((float) pr.done() / Math.max(1L, pr.total()), 0f, t.divider, t.accent, 0, t.dpF(2f));
            card.addView(bar, ExtPageHelper.llp(MP, t.dp(4), 0, t.dp(6), 0, 0));
            String amt = (pr.files()
                ? (pr.done() + " / " + pr.total() + " " + NativeTheme.t("个文件"))
                : (ExtCoreModels.formatMb(pr.done()) + " / " + ExtCoreModels.formatMb(pr.total())))
                + (pr.via().isEmpty() ? "" : (" · " + NativeTheme.f("来自 {0}", pr.via())));
            ExtPageHelper.addLine(card, t, 11.5f, t.tokens.fg3Decor, amt, 3);
        }
        if ("gh".equals(c.id()) && instReady) {
            LinearLayout ghBox = ExtPageHelper.vBox(ctx);
            ghBox.setPadding(0, t.dp(8), 0, 0);
            card.addView(ghBox, new LinearLayout.LayoutParams(MP, WC));
            actions.onInlineGhBoxCreated(ghBox);
        }

        LinearLayout more = buildCompDetail(ctx, t, c, st, zh, actions);
        more.setVisibility(compExpanded.contains(c.id()) ? View.VISIBLE : View.GONE);
        card.addView(more, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));

        View div = new View(ctx);
        div.setBackgroundColor(t.divider);
        card.addView(div, ExtPageHelper.llp(MP, t.borderPx(1f), 0, t.dp(10), 0, t.dp(8)));
        ExtPageHelper.WrapRow foot = new ExtPageHelper.WrapRow(ctx, t.dp(8), t.dp(6));
        String dk = "ok".equals(st) ? "ok"
            : (("outdated".equals(st) || "damaged".equals(st) || "error".equals(st)) ? "err"
                : ("absent".equals(st) ? "neutral" : "warn"));
        String pillText = unsup && !"removing".equals(st)
            ? NativeTheme.t("mali".equals(c.gpuNeed()) ? "需要 Mali GPU" : "需要骁龙")
            : ExtModulesCompHelper.compShortStatus(c, st);
        foot.addView(new PageShellKit.StatusPill(ctx, t, dk, pillText, true));
        addCompBtns(foot, ctx, t, c, st, name, miss.isEmpty(), compOff, canToggleOff, compBusy, compRemoving, actions);
        card.addView(foot, new LinearLayout.LayoutParams(MP, WC));
        card.setClickable(true);
        card.setOnClickListener(v -> actions.onToggleExpand(c.id(), more));
        return card;
    }

    private static LinearLayout buildCompDetail(
        Context ctx, NativeTheme t, ExtCoreModels.ComponentItem c, String st, boolean zh, CompCardActions actions
    ) {
        LinearLayout more = ExtPageHelper.vBox(ctx);
        String desc = c.desc().pick(zh);
        if (!desc.isEmpty()) ExtPageHelper.addLine(more, t, 12.5f, t.fgSub, desc, 0);
        if ("outdated".equals(st) && !c.available()) {
            ExtPageHelper.addLine(more, t, 12f, t.warnColor,
                NativeTheme.t("工具包更新过，组件库里暂时没有适配当前工具包的版本；先更新工具包，或点「检查更新」重新拉一次清单。"), 3);
        }
        boolean instReady = "ok".equals(st) || "update".equals(st);
        if (instReady && !c.bin().isEmpty()) {
            ExtPageHelper.addLine(more, t, 11.5f, t.tokens.fg3Decor, NativeTheme.t("命令：") + " " + String.join(" ", c.bin()), 3)
                .setTypeface(t.monoTypeface);
        }
        List<String> meta = new ArrayList<>();
        if (c.available() && !"ok".equals(st)) {
            meta.add(NativeTheme.f("下载约 {0}，装好后约 {1}", ExtCoreModels.formatMb(c.bytes()), ExtCoreModels.formatMb(c.installed())));
        }
        if ("community".equals(c.source())) meta.add(NativeTheme.t("社区"));
        if (!c.verified()) meta.add(NativeTheme.t("未经真机验证"));
        if (!c.license().isEmpty() && !"ok".equals(st)) meta.add(c.license());
        if (!meta.isEmpty()) ExtPageHelper.addLine(more, t, 11.5f, t.tokens.fg3Decor, String.join(" · ", meta), 3);
        if ((c.homepage().startsWith("https://") || c.homepage().startsWith("http://")) && !"ok".equals(st)) {
            TextView lk = ExtPageHelper.addLine(more, t, 12f, t.accent, c.homepage(), 3);
            lk.setClickable(true);
            lk.setOnClickListener(v -> actions.onOpenHomepage(c.homepage()));
        }
        return more;
    }

    private static void addCompBtns(
        ExtPageHelper.WrapRow row, Context ctx, NativeTheme t, ExtCoreModels.ComponentItem c, String st,
        String name, boolean depsOk, Set<String> compOff, boolean canToggleOff, Set<String> compBusy, Set<String> compRemoving,
        CompCardActions actions
    ) {
        boolean busy = compBusy.contains(c.id()) || compRemoving.contains(c.id());
        if ("removing".equals(st)) {
            row.addView(ExtPageHelper.tv(ctx, t, 11.5f, false, t.tokens.fg3Decor, NativeTheme.t("正在卸载，这一步不能取消，请等待完成")));
        } else if (!c.unsupported().isEmpty() && !"ok".equals(st)) {
            row.addView(ExtPageHelper.tv(ctx, t, 12f, false, t.tokens.fg3Decor, NativeTheme.t("本机用不了")));
        } else if ("absent".equals(st) && c.available()) {
            ExtPageHelper.addActBtn(row, ctx, t, UiCopy.install() + " " + ExtCoreModels.formatMb(c.bytes()), "ghost", !busy && depsOk,
                () -> actions.onInstall(c, name));
        } else if ("downloading".equals(st) || "verifying".equals(st)) {
            ExtPageHelper.addActBtn(row, ctx, t, UiCopy.cancel(), "ghost", !busy, () -> actions.onCancel(c.id()));
        } else if ("ok".equals(st)) {
            boolean isOff = compOff.contains(c.id());
            ExtPageHelper.addActBtn(row, ctx, t, isOff ? UiCopy.enable() : UiCopy.disable(), "ghost", !busy && canToggleOff,
                () -> actions.onToggleOff(c.id(), isOff));
            ExtPageHelper.addActBtn(row, ctx, t, UiCopy.uninstall(), "ghost", !busy, () -> actions.onRemove(c, name));
        } else if ("update".equals(st) || "outdated".equals(st) || "damaged".equals(st) || "error".equals(st)) {
            if (c.available()) {
                ExtPageHelper.addActBtn(row, ctx, t, "update".equals(st) ? NativeTheme.t("更新") : NativeTheme.t("重新安装"),
                    "primary", !busy && depsOk, () -> actions.onInstall(c, name));
            }
            if (!c.installedVersion().isEmpty()) {
                ExtPageHelper.addActBtn(row, ctx, t, UiCopy.uninstall(), "ghost", !busy, () -> actions.onRemove(c, name));
            }
            if ("outdated".equals(st) && !c.available()) {
                ExtPageHelper.addActBtn(row, ctx, t, NativeTheme.t("检查更新"), "ghost", !busy, actions::onCheckUpdates);
            }
        }
    }

    static void renderGhInto(
        Context ctx, NativeTheme t, LinearLayout box, ExtCoreModels.GhAuthState ghState, boolean ghBusy, GhActions actions
    ) {
        box.removeAllViews();
        View sep = new View(ctx);
        sep.setBackgroundColor(t.divider);
        box.addView(sep, ExtPageHelper.llp(MP, t.borderPx(1f), 0, 0, 0, t.dp(8)));
        ExtCoreModels.GhJob j = ghState.job();
        if (j != null && "starting".equals(j.state())) {
            ExtPageHelper.addLine(box, t, 12.5f, t.fgSub, NativeTheme.t("正在向 GitHub 申请一次性码…"), 0);
            ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
            ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.cancel(), "ghost", !ghBusy, () -> actions.onAction("cancel", ""));
            box.addView(acts, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));
            return;
        }
        if (j != null && "waiting".equals(j.state())) {
            ExtPageHelper.addLine(box, t, 12.5f, t.fgSub, NativeTheme.t("在浏览器里输入这个一次性码，授权后这里会自动完成："), 0);
            TextView codeTv = ExtPageHelper.tv(ctx, t, 20f, true, t.fg, j.userCode());
            codeTv.setTypeface(t.monoTypeface);
            codeTv.setLetterSpacing(0.12f);
            codeTv.setClickable(true);
            codeTv.setOnClickListener(v -> actions.onCopyCode(j.userCode()));
            box.addView(codeTv, ExtPageHelper.llp(WC, WC, 0, t.dp(6), 0, t.dp(6)));
            ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
            ExtPageHelper.addActBtn(acts, ctx, t, NativeTheme.t("复制并打开浏览器"), "primary", !ghBusy,
                () -> actions.onCopyAndOpen(j.userCode(), j.effectiveUrl()));
            ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.cancel(), "ghost", !ghBusy, () -> actions.onAction("cancel", ""));
            box.addView(acts, new LinearLayout.LayoutParams(MP, WC));
            return;
        }
        List<ExtCoreModels.GhAccount> accs = ghState.accounts();
        if (accs.isEmpty()) {
            ExtPageHelper.addLine(box, t, 12.5f, t.tokens.fg3Decor, NativeTheme.t("还没登录 GitHub。登录后 gh 和 git 推送都能用。"), 0);
        } else {
            for (ExtCoreModels.GhAccount a : accs) {
                ExtPageHelper.WrapRow row = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(4));
                row.addView(ExtPageHelper.tv(ctx, t, 13f, true, t.fg, "@" + a.login()));
                if (a.active() && accs.size() > 1) {
                    row.addView(new PageShellKit.StatusPill(ctx, t, "acc", NativeTheme.t("当前"), false));
                }
                if (!a.ok()) row.addView(new PageShellKit.StatusPill(ctx, t, "warn", NativeTheme.t("登录已失效"), false));
                if (!a.active()) {
                    ExtPageHelper.addActBtn(row, ctx, t, NativeTheme.t("切换到这个"), "ghost", !ghBusy, () -> actions.onAction("switch", a.login()));
                }
                ExtPageHelper.addActBtn(row, ctx, t, NativeTheme.t("退出"), "ghost", !ghBusy, () -> actions.onConfirmLogout(a.login()));
                box.addView(row, ExtPageHelper.llp(MP, WC, 0, t.dp(4), 0, 0));
            }
        }
        if (j != null && "error".equals(j.state())) {
            ExtPageHelper.addLine(box, t, 12f, t.errColor,
                "timeout".equals(j.error()) ? NativeTheme.t("一次性码过期了，重新登录吧") : NativeTheme.f("登录失败：{0}", j.error()), 4);
        }
        if (!ghState.error().isEmpty()) ExtPageHelper.addLine(box, t, 12f, t.errColor, ghState.error(), 4);
        ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
        ExtPageHelper.addActBtn(acts, ctx, t,
            accs.isEmpty() ? NativeTheme.t("登录 GitHub") : NativeTheme.t("再登录一个账号"),
            "primary", !ghBusy, () -> actions.onAction("login", ""));
        box.addView(acts, ExtPageHelper.llp(MP, WC, 0, t.dp(8), 0, 0));
    }
}

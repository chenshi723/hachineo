package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ExtManageModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** 扩展页「常用指令 / MCP 服务器」行构建、筛选条与密钥标签辅助（从 ExtMcpCmdsSection 拆分，保持单文件 <= 450 行）。 */
final class ExtMcpCmdsHelper {
    private static final int MP = ExtPageHelper.MP;
    private static final int WC = ExtPageHelper.WC;

    record CmdFormFields(EditText nameEt, EditText descEt, EditText hintEt, EditText bodyEt, TextView errTv) {}
    record McpFormFields(
        EditText nameEt, EditText targetEt, EditText envEt, TextView errTv,
        FormControlsKit.SegmentedBar trBar, LinearLayout curSecretsBox, Runnable syncHints
    ) {}

    interface McpRowActions {
        void onEnable(ExtManageModels.McpItem m);
        void onDisable(ExtManageModels.McpItem m);
        void onEdit(ExtManageModels.McpItem m);
        void onForget(ExtManageModels.McpItem m);
        void onRemove(ExtManageModels.McpItem m);
    }

    private ExtMcpCmdsHelper() {}

    static List<FormControlsKit.SegmentedBar.Option> buildCmdScopeOptions(ExtManageModels.CommandsResponse cmdsData) {
        String proj = cmdsData.workspaceBaseName();
        List<FormControlsKit.SegmentedBar.Option> opts = new ArrayList<>(2);
        for (ExtManageModels.CmdScope s : cmdsData.scopes()) {
            String base = "project".equals(s.scope())
                ? NativeTheme.f("本项目（{0}）", proj)
                : NativeTheme.t("所有项目");
            opts.add(new FormControlsKit.SegmentedBar.Option(s.scope(), base + " (" + s.items().size() + ")"));
        }
        if (opts.isEmpty()) {
            opts.add(new FormControlsKit.SegmentedBar.Option("user", NativeTheme.t("所有项目")));
            opts.add(new FormControlsKit.SegmentedBar.Option("project", NativeTheme.f("本项目（{0}）", proj)));
        }
        return opts;
    }

    static View buildCommandRow(
        Context ctx,
        NativeTheme t,
        ExtManageModels.CmdItem c,
        boolean disabled,
        Runnable onInsert,
        Runnable onEdit,
        Runnable onDelete
    ) {
        LinearLayout row = ExtPageHelper.vBox(ctx);
        row.setPadding(0, t.dp(10), 0, t.dp(10));
        ExtPageHelper.WrapRow head = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(4));
        TextView nt = ExtPageHelper.tv(ctx, t, 14.5f, true, t.fg, "/" + c.name());
        nt.setTypeface(t.monoTypeface);
        head.addView(nt);
        if (!c.hint().isEmpty()) {
            TextView ht = ExtPageHelper.tv(ctx, t, 12f, false, t.tokens.fg3Decor, c.hint());
            ht.setTypeface(t.monoTypeface);
            head.addView(ht);
        }
        row.addView(head, new LinearLayout.LayoutParams(MP, WC));
        if (!c.description().isEmpty()) ExtPageHelper.addLine(row, t, 12.5f, t.fgSub, c.description(), 3);
        String snip = c.snippet(240);
        if (!snip.isEmpty()) {
            TextView sv = ExtPageHelper.addLine(row, t, 12f, t.tokens.fg3Decor, snip, 3);
            sv.setMaxLines(3);
            sv.setEllipsize(TextUtils.TruncateAt.END);
        }
        ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
        ExtPageHelper.addActBtn(acts, ctx, t, NativeTheme.t("插入输入框"), "ghost", true, onInsert);
        if (c.editable()) {
            ExtPageHelper.addActBtn(acts, ctx, t, NativeTheme.t("修改"), "ghost", !disabled, onEdit);
        }
        ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.delete(), "ghost", !disabled, onDelete);
        row.addView(acts, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));
        return row;
    }

    static CmdFormFields populateCommandForm(
        Context ctx, NativeTheme t, LinearLayout b, ExtManageModels.CmdItem editing
    ) {
        ExtPageHelper.addLine(b, t, 12f, t.tokens.fg3Decor, NativeTheme.t("名字（输入框里打 /名字 调用；字母、数字、- 和 _）"), 0);
        LinearLayout nameRow = ExtPageHelper.hBox(ctx);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView slash = ExtPageHelper.tv(ctx, t, 15f, true, t.tokens.fg3Decor, "/");
        slash.setTypeface(t.monoTypeface);
        nameRow.addView(slash, ExtPageHelper.llp(WC, WC, 0, 0, t.dp(4), 0));
        EditText nameEt = ExtPageHelper.styledEdit(ctx, t, "issue", true, 1);
        nameEt.setFilters(new InputFilter[] { new InputFilter.LengthFilter(40) });
        nameRow.addView(nameEt, new LinearLayout.LayoutParams(0, WC, 1f));
        b.addView(nameRow, ExtPageHelper.llp(MP, WC, 0, t.dp(4), 0, 0));

        ExtPageHelper.addLine(b, t, 12f, t.tokens.fg3Decor, NativeTheme.t("说明（显示在 / 列表里，可不填）"), 10);
        EditText descEt = ExtPageHelper.styledEdit(ctx, t, NativeTheme.t("例如：按议题模板整理问题"), false, 1);
        descEt.setFilters(new InputFilter[] { new InputFilter.LengthFilter(200) });
        b.addView(descEt, ExtPageHelper.llp(MP, WC, 0, t.dp(4), 0, 0));

        ExtPageHelper.addLine(b, t, 12f, t.tokens.fg3Decor, NativeTheme.t("参数提示（可不填）"), 10);
        EditText hintEt = ExtPageHelper.styledEdit(ctx, t, NativeTheme.t("例如：<问题描述>"), false, 1);
        hintEt.setFilters(new InputFilter[] { new InputFilter.LengthFilter(80) });
        b.addView(hintEt, ExtPageHelper.llp(MP, WC, 0, t.dp(4), 0, 0));

        ExtPageHelper.addLine(b, t, 12f, t.tokens.fg3Decor, NativeTheme.isCodex()
            ? NativeTheme.t("指令内容（发给 Codex 的话；$ARGUMENTS 换成 /名字 后面跟的内容）")
            : NativeTheme.t("指令内容（发给 Antigravity 的话；$ARGUMENTS 换成 /名字 后面跟的内容）"), 10);
        EditText bodyEt = ExtPageHelper.styledEdit(ctx, t,
            NativeTheme.t("例如：把下面的问题整理成 GitHub 议题：标题一句话，正文分「现象」「复现步骤」「期望」三段。\n\n$ARGUMENTS"), false, 6);
        b.addView(bodyEt, ExtPageHelper.llp(MP, WC, 0, t.dp(4), 0, 0));

        TextView errTv = ExtPageHelper.addLine(b, t, 12f, t.errColor, "", 6);
        errTv.setVisibility(View.GONE);
        if (editing != null) {
            nameEt.setText(editing.name());
            descEt.setText(editing.description());
            hintEt.setText(editing.hint());
            bodyEt.setText(editing.body());
        }
        return new CmdFormFields(nameEt, descEt, hintEt, bodyEt, errTv);
    }

    static McpFormFields populateMcpForm(
        Context ctx, NativeTheme t, LinearLayout b, ExtManageModels.McpDetail editing,
        String[] curTr, Set<String> dropEnv, Set<String> dropHdr
    ) {
        boolean isEdit = editing != null;
        if (isEdit) {
            ExtPageHelper.addLine(b, t, 12f, t.okColor,
                NativeTheme.f("正在编辑 {0}：留空 = 保留原值，点 × 删掉，填新的替换", editing.name()), 0);
        }
        FormControlsKit.SegmentedBar trBar = new FormControlsKit.SegmentedBar(ctx, t);
        trBar.setOptions(new String[] { "stdio", "http" }, new String[] { "stdio", "http" });
        trBar.setSelected(curTr[0]);
        b.addView(trBar, ExtPageHelper.llp(MP, WC, 0, t.dp(isEdit ? 8 : 0), 0, 0));

        EditText nameEt = ExtPageHelper.styledEdit(ctx, t, NativeTheme.t("名字（字母、数字、- _ .）"), true, 1);
        EditText targetEt = ExtPageHelper.styledEdit(ctx, t, NativeTheme.t("命令（stdio）或网址（http）"), true, 1);
        PageShellKit.BannerView ipBanner = new PageShellKit.BannerView(ctx, t, "info", "");
        ipBanner.setVisibility(View.GONE);
        EditText envEt = ExtPageHelper.styledEdit(ctx, t, "", true, 3);
        LinearLayout curSecretsBox = ExtPageHelper.vBox(ctx);
        curSecretsBox.setVisibility(View.GONE);
        TextView errTv = ExtPageHelper.tv(ctx, t, 12f, false, t.errColor, "");
        errTv.setVisibility(View.GONE);

        b.addView(nameEt, ExtPageHelper.llp(MP, WC, 0, t.dp(10), 0, 0));
        b.addView(targetEt, ExtPageHelper.llp(MP, WC, 0, t.dp(8), 0, 0));
        b.addView(ipBanner, ExtPageHelper.llp(MP, WC, 0, t.dp(8), 0, 0));
        b.addView(envEt, ExtPageHelper.llp(MP, WC, 0, t.dp(8), 0, 0));
        b.addView(curSecretsBox, ExtPageHelper.llp(MP, WC, 0, t.dp(8), 0, 0));
        b.addView(errTv, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));

        if (isEdit) {
            nameEt.setText(editing.name());
            targetEt.setText(editing.target());
        }
        Runnable syncHints = () -> {
            boolean stdio = "stdio".equals(curTr[0]);
            envEt.setHint(stdio
                ? NativeTheme.t("环境变量，可选，每行一条（KEY=值）")
                : NativeTheme.t("请求头，可选，每行一条（Header: 值），例如 Authorization: Bearer 你的令牌"));
            if (stdio) { ipBanner.setVisibility(View.GONE); return; }
            boolean lan = ExtManageModels.isPrivateOrLanUrl(textOf(targetEt));
            ipBanner.setBanner(lan ? "warn" : "info", lan
                ? NativeTheme.t("这像是一个局域网地址：服务器在本机的话，请改成 http://127.0.0.1:端口，局域网 IP 一变就断连")
                : NativeTheme.t("服务器在本机就填 http://127.0.0.1:端口 最稳；局域网 IP 会随网络切换而变化，导致断连"));
            ipBanner.setVisibility(View.VISIBLE);
        };
        trBar.setOnSelect(id -> { curTr[0] = id; syncHints.run(); });
        targetEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b2, int c) {}
            @Override public void afterTextChanged(Editable s) { syncHints.run(); }
        });
        syncHints.run();
        if (isEdit) renderSecretChips(ctx, t, curSecretsBox, editing, dropEnv, dropHdr);
        return new McpFormFields(nameEt, targetEt, envEt, errTv, trBar, curSecretsBox, syncHints);
    }

    static List<PageShellKit.FilterChipStrip.ChipSpec> buildMcpFilterSpecs(List<ExtManageModels.McpItem> mcpItems) {
        int ok = 0, cfg = 0, bad = 0, off = 0, cloud = 0, local = 0, remote = 0;
        for (ExtManageModels.McpItem m : mcpItems) {
            for (String tg : m.tags()) {
                switch (tg) {
                    case "ok" -> ok++;
                    case "cfg" -> cfg++;
                    case "bad" -> bad++;
                    case "off" -> off++;
                    case "cloud" -> cloud++;
                    case "local" -> local++;
                    case "remote" -> remote++;
                    default -> { /* 忽略未知标签 */ }
                }
            }
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = new ArrayList<>();
        specs.add(new PageShellKit.FilterChipStrip.ChipSpec("", NativeTheme.t("全部"), mcpItems.size()));
        if (ok > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("ok", NativeTheme.t("已连接"), ok));
        if (cfg > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("cfg", NativeTheme.t("已配置"), cfg));
        if (bad > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("bad", NativeTheme.t("连不上"), bad));
        if (off > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("off", NativeTheme.t("已停用"), off));
        if (cloud > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("cloud", NativeTheme.t("账户连接器"), cloud));
        if (local > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("local", NativeTheme.t("本地"), local));
        if (remote > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("remote", NativeTheme.t("远程"), remote));
        return specs;
    }

    static View buildMcpRow(
        Context ctx,
        NativeTheme t,
        ExtManageModels.McpItem m,
        boolean disabled,
        McpRowActions actions
    ) {
        LinearLayout row = ExtPageHelper.vBox(ctx);
        row.setPadding(0, t.dp(10), 0, t.dp(10));
        ExtPageHelper.WrapRow head = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(4));
        head.addView(ExtPageHelper.tv(ctx, t, 14.5f, true, t.fg, m.name()));
        boolean cfgUnverified = m.isConfiguredUnverified();
        if (m.cloud()) {
            head.addView(new PageShellKit.StatusPill(ctx, t, "acc", NativeTheme.t("账户连接器"), false));
        } else if (m.disabled()) {
            head.addView(new PageShellKit.StatusPill(ctx, t, "warn", NativeTheme.t("已停用"), false));
        } else {
            String pillKind = cfgUnverified ? "neutral" : (m.ok() ? "ok" : "warn");
            head.addView(new PageShellKit.StatusPill(ctx, t, pillKind, NativeTheme.t(m.isRemote() ? "远程" : "本地"), true));
        }
        row.addView(head, new LinearLayout.LayoutParams(MP, WC));

        if (!m.target().isEmpty()) {
            TextView tvT = ExtPageHelper.addLine(row, t, 12f, t.tokens.fg3Decor, m.target(), 3);
            tvT.setTypeface(t.monoTypeface);
            tvT.setMaxLines(2);
            tvT.setEllipsize(TextUtils.TruncateAt.END);
        }
        if (!m.hdr().isEmpty()) {
            ExtPageHelper.addLine(row, t, 11.5f, t.fgSub, NativeTheme.t("请求头") + ": " + m.hdr(), 2);
        }
        String stText = m.disabled()
            ? (NativeTheme.isCodex()
                ? NativeTheme.t("已停用：Codex 不会连它，定义存着，点启用就加回来。")
                : NativeTheme.t("已停用：Antigravity 不会连它，定义存着，点启用就加回来。"))
            : (cfgUnverified ? NativeTheme.t("已配置（下轮对话连接）") : m.status());
        if (!stText.isEmpty()) {
            int stCol = (m.disabled() || cfgUnverified) ? t.tokens.fg3Decor : (m.ok() ? t.okColor : t.warnColor);
            ExtPageHelper.addLine(row, t, 12f, stCol, stText, 3);
        }
        if (!m.cloud()) {
            ExtPageHelper.WrapRow acts = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
            if (m.disabled()) {
                ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.enable(), "primary", !disabled, () -> actions.onEnable(m));
                ExtPageHelper.addActBtn(acts, ctx, t, NativeTheme.t("编辑"), "ghost", !disabled, () -> actions.onEdit(m));
                ExtPageHelper.addActBtn(acts, ctx, t, NativeTheme.t("移除"), "ghost", !disabled, () -> actions.onForget(m));
            } else {
                if (m.user()) {
                    ExtPageHelper.addActBtn(acts, ctx, t, UiCopy.disable(), "ghost", !disabled, () -> actions.onDisable(m));
                    ExtPageHelper.addActBtn(acts, ctx, t, NativeTheme.t("编辑"), "ghost", !disabled, () -> actions.onEdit(m));
                }
                ExtPageHelper.addActBtn(acts, ctx, t, NativeTheme.t("移除"), "ghost", !disabled, () -> actions.onRemove(m));
            }
            row.addView(acts, ExtPageHelper.llp(MP, WC, 0, t.dp(6), 0, 0));
            if (m.user() || m.disabled()) {
                row.setOnLongClickListener(v -> {
                    actions.onEdit(m);
                    return true;
                });
            }
        }
        return row;
    }

    static void renderSecretChips(
        Context ctx,
        NativeTheme t,
        LinearLayout box,
        ExtManageModels.McpDetail ed,
        Set<String> dropEnv,
        Set<String> dropHdr
    ) {
        box.removeAllViews();
        List<String> keepHdr = ExtManageModels.remainingKeys(ed.headerNames(), dropHdr);
        List<String> keepEnv = ExtManageModels.remainingKeys(ed.envNames(), dropEnv);
        if (keepHdr.isEmpty() && keepEnv.isEmpty()) {
            box.setVisibility(View.GONE);
            return;
        }
        box.setVisibility(View.VISIBLE);
        if (!keepHdr.isEmpty()) {
            addSecretGroup(ctx, t, box, NativeTheme.t("现有请求头"), keepHdr, k -> {
                dropHdr.add(k);
                renderSecretChips(ctx, t, box, ed, dropEnv, dropHdr);
            });
        }
        if (!keepEnv.isEmpty()) {
            addSecretGroup(ctx, t, box, NativeTheme.t("现有环境变量"), keepEnv, k -> {
                dropEnv.add(k);
                renderSecretChips(ctx, t, box, ed, dropEnv, dropHdr);
            });
        }
    }

    private static void addSecretGroup(
        Context ctx,
        NativeTheme t,
        LinearLayout host,
        String label,
        List<String> keys,
        Consumer<String> onDrop
    ) {
        ExtPageHelper.addLine(host, t, 11.5f, t.tokens.fg3Decor, label + "：", 4);
        ExtPageHelper.WrapRow row = new ExtPageHelper.WrapRow(ctx, t.dp(6), t.dp(6));
        for (String k : keys) {
            TextView chip = ExtPageHelper.tv(ctx, t, 12f, false, t.fgSub, k + " ×");
            chip.setTypeface(t.monoTypeface);
            chip.setClickable(true);
            chip.setFocusable(true);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(t.tokens.bg3);
            gd.setCornerRadius(t.dpF(SkinPageMetrics.chipCornerDp(t.tokens.rules)));
            gd.setStroke(t.borderPx(1f), t.border);
            chip.setBackground(gd);
            chip.setPadding(t.dp(9), t.dp(4), t.dp(9), t.dp(4));
            chip.setContentDescription(NativeTheme.t("从配置里删掉") + " " + k);
            chip.setOnClickListener(v -> onDrop.accept(k));
            row.addView(chip);
        }
        host.addView(row, ExtPageHelper.llp(MP, WC, 0, t.dp(4), 0, 0));
    }

    static FormControlsKit.GoldenDialog buildSubConfirmDialog(
        Context ctx,
        NativeTheme t,
        String title,
        String message,
        String okLabel,
        Runnable onOk
    ) {
        FormControlsKit.GoldenDialog cd = FormControlsKit.GoldenDialog.compact(ctx, t, title);
        TextView msg = ExtPageHelper.tv(ctx, t, 14f, false, t.fgSub, message);
        msg.setLineSpacing(t.dpF(3f), 1f);
        cd.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        cd.addFooterButton(UiCopy.cancel(), "ghost", cd::dismiss);
        cd.addFooterButton(okLabel, "danger", () -> {
            cd.dismiss();
            onOk.run();
        });
        return cd;
    }

    static void applyRefreshedMcpDetail(
        Context ctx, NativeTheme t, McpFormFields f, ExtManageModels.McpDetail nd,
        String[] curTr, Set<String> dropEnv, Set<String> dropHdr
    ) {
        curTr[0] = nd.transport();
        dropEnv.clear(); dropHdr.clear();
        f.trBar().setSelected(nd.transport());
        f.nameEt().setText(nd.name());
        f.targetEt().setText(nd.target());
        f.envEt().setText("");
        f.syncHints().run();
        renderSecretChips(ctx, t, f.curSecretsBox(), nd, dropEnv, dropHdr);
    }

    static String buildTransportSwitchWarning(
        String tr, ExtManageModels.McpDetail detail, Set<String> dropEnv, Set<String> dropHdr
    ) {
        if (detail == null) return "";
        List<String> droppedHdr = ExtManageModels.droppedHeadersOnStdioSwitch(tr, detail.headerNames(), dropHdr);
        if (!droppedHdr.isEmpty()) {
            return NativeTheme.f("stdio 不保存请求头：{0} 会被丢掉，继续吗？", ExtPageHelper.joinList(droppedHdr));
        }
        List<String> droppedEnv = ExtManageModels.droppedEnvOnHttpSwitch(tr, detail.envNames(), dropEnv);
        if (!droppedEnv.isEmpty()) {
            return NativeTheme.f("http 不保存环境变量：{0} 会被丢掉，继续吗？", ExtPageHelper.joinList(droppedEnv));
        }
        return "";
    }

    static String formatMcpSubmitError(boolean isEdit, boolean conflict, String message) {
        if (conflict) {
            return isEdit
                ? NativeTheme.t("配置已在别处修改，已刷新为最新内容，请核对后再次提交")
                : NativeTheme.t("配置已在别处修改，已获取最新版本，请核对后再次点击提交");
        }
        return isEdit ? NativeTheme.f("编辑失败：{0}", message) : NativeTheme.f("添加失败：{0}", message);
    }

    static String textOf(EditText et) {
        return et.getText() == null ? "" : et.getText().toString();
    }
}

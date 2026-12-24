package ha.chi.neo.ui.pages;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.net.NativeExtClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 扩展页「模块 / 可选组件」文案映射、图标色板、筛选与依赖名解析辅助（从 ExtModulesComponentsSection 拆分）。 */
final class ExtModulesCompHelper {
    private ExtModulesCompHelper() {}

    static List<PageShellKit.FilterChipStrip.ChipSpec> buildCompFilterSpecs(
        List<ExtCoreModels.ComponentItem> all,
        Set<String> compRemoving
    ) {
        Map<String, Integer> cats = new LinkedHashMap<>();
        int inst = 0;
        int upd = 0;
        for (ExtCoreModels.ComponentItem c : all) {
            String st = compRemoving.contains(c.id()) ? "removing" : c.state();
            if ("ok".equals(st) || "removing".equals(st)) inst++;
            if (isCompUpdateLike(st)) upd++;
            String ck = "cat:" + c.effectiveCategory();
            cats.put(ck, cats.getOrDefault(ck, 0) + 1);
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = new ArrayList<>();
        specs.add(new PageShellKit.FilterChipStrip.ChipSpec("", NativeTheme.t("全部"), all.size()));
        if (inst > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("inst", NativeTheme.t("已装"), inst));
        if (upd > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("upd", NativeTheme.t("要更新"), upd));
        for (String cat : ExtCoreModels.KNOWN_CATEGORIES) {
            Integer n = cats.get("cat:" + cat);
            if (n != null && n > 0) {
                specs.add(new PageShellKit.FilterChipStrip.ChipSpec("cat:" + cat, catLabel(cat), n));
            }
        }
        return specs;
    }

    static boolean matchesCompFilter(String compFilter, ExtCoreModels.ComponentItem c, String st) {
        if (compFilter.isEmpty()) return true;
        if ("inst".equals(compFilter)) return "ok".equals(st) || "removing".equals(st);
        if ("upd".equals(compFilter)) return isCompUpdateLike(st);
        return compFilter.equals("cat:" + c.effectiveCategory());
    }

    private static boolean isCompUpdateLike(String st) {
        return "update".equals(st) || "outdated".equals(st) || "damaged".equals(st) || "error".equals(st);
    }

    static List<String> collectModUseLabels(List<String> uses) {
        List<String> out = new ArrayList<>(uses.size());
        for (String u : uses) out.add(modUseLabel(u));
        return out;
    }

    static List<String> collectModDepLabels(
        List<String> depIds,
        Map<String, ExtCoreModels.ModuleItem> byId,
        boolean zh
    ) {
        List<String> out = new ArrayList<>();
        for (String id : depIds) {
            ExtCoreModels.ModuleItem dm = byId.get(id);
            if (dm != null && !dm.required()) out.add(dm.displayLabel(zh));
        }
        return out;
    }

    static List<String> collectModUserLabels(
        List<String> userIds,
        Map<String, ExtCoreModels.ModuleItem> byId,
        boolean zh
    ) {
        List<String> out = new ArrayList<>(userIds.size());
        for (String uid : userIds) {
            out.add(byId.containsKey(uid) ? byId.get(uid).displayLabel(zh) : uid);
        }
        return out;
    }

    static List<String> collectCompDepNames(List<ExtCoreModels.CompDep> deps, boolean zh) {
        List<String> out = new ArrayList<>(deps.size());
        for (ExtCoreModels.CompDep d : deps) {
            String dn = d.name().pick(zh);
            out.add(dn.isEmpty() ? d.id() : dn);
        }
        return out;
    }

    static String modStateLabel(String s) {
        return switch (s) {
            case "absent" -> NativeTheme.t("未安装");
            case "downloading" -> NativeTheme.t("下载中");
            case "verifying" -> NativeTheme.t("校验中");
            case "installing" -> NativeTheme.t("正在装进工具包…");
            case "removing" -> NativeTheme.t("正在卸载…");
            case "ok" -> NativeTheme.t("已安装");
            case "error" -> NativeTheme.t("安装失败");
            default -> s;
        };
    }

    static String compShortStatus(ExtCoreModels.ComponentItem c, String st) {
        if ("outdated".equals(st) && !c.available()) {
            return NativeTheme.t("工具包更新过，暂无适配版本");
        }
        return switch (st) {
            case "ok" -> NativeTheme.t("已装");
            case "update" -> NativeTheme.t("可更新");
            case "absent" -> NativeTheme.t(c.available() ? "未装" : "暂无适配版本");
            case "downloading" -> NativeTheme.t("下载中");
            case "verifying" -> NativeTheme.t("校验中");
            case "installing" -> NativeTheme.t("正在装进工具包…");
            case "removing" -> NativeTheme.t("正在卸载…");
            case "outdated" -> NativeTheme.t("工具包已更新，需要重新安装");
            case "damaged" -> NativeTheme.t("安装不完整，需要重新安装");
            case "error" -> NativeTheme.t("安装失败");
            default -> st;
        };
    }

    static String modUseLabel(String u) {
        return switch (u) {
            case "claude" -> NativeTheme.isCodex()
                ? NativeTheme.t("Codex CLI 本身")
                : NativeTheme.t("Antigravity CLI (agy) 本身");
            case "git" -> NativeTheme.t("git 面板");
            case "terminal" -> NativeTheme.t("终端");
            case "shizuku" -> NativeTheme.t("Shizuku 一键启动（无线调试）");
            case "search" -> NativeTheme.isCodex()
                ? NativeTheme.t("Codex 搜代码、看差异")
                : NativeTheme.t("Antigravity 搜代码、看差异");
            case "native-build" -> NativeTheme.t("编译原生程序");
            case "apk" -> NativeTheme.t("打 APK");
            case "usb-adb" -> NativeTheme.t("USB 调试");
            case "gpu-components" -> NativeTheme.t("GPU 组件（Blender、浏览器等）");
            case "media" -> NativeTheme.t("音视频处理");
            case "docs" -> NativeTheme.t("排版、表格分析、图片处理");
            default -> u;
        };
    }

    static String catLabel(String cat) {
        return switch (cat) {
            case "dev" -> NativeTheme.t("开发工具");
            case "office" -> NativeTheme.t("文档办公");
            case "media" -> NativeTheme.t("图像影音");
            case "science" -> NativeTheme.t("科学计算");
            case "eda" -> NativeTheme.t("电子设计");
            case "cad" -> NativeTheme.t("3D 与建模");
            case "ai" -> NativeTheme.t("AI 推理");
            case "gpu" -> NativeTheme.t("GPU 与驱动");
            case "net" -> NativeTheme.t("网络");
            case "mcp" -> "MCP";
            default -> NativeTheme.t("其他");
        };
    }

    static int catColor(String cat) {
        return switch (cat) {
            case "gpu", "cad" -> 0xFFC96442;
            case "media" -> 0xFFB5532F;
            case "office", "net" -> 0xFF2F6AA8;
            case "science", "mcp" -> 0xFF7650C0;
            case "eda" -> 0xFF9A6A00;
            case "ai" -> 0xFF3D7A2A;
            default -> 0xFF5D594F;
        };
    }

    static String catIcon(String cat) {
        return switch (cat) {
            case "gpu", "cad" -> "ic_cube";
            case "media" -> "ic_play";
            case "office" -> "ic_file";
            case "science" -> "ic_gauge";
            case "eda" -> "ic_bolt";
            case "ai" -> "ic_spark";
            case "dev" -> "ic_wrench";
            case "net" -> "ic_tool_web";
            case "mcp" -> "ic_plug";
            default -> "ic_puzzle";
        };
    }

    static final class GhAuthController {
        private static final int MP = ExtPageHelper.MP, WC = ExtPageHelper.WC;
        private final ExtPageView page;
        private final LinearLayout standaloneRoot, standaloneBox;
        private final PageShellKit.SectionHeader header;
        private final PageShellKit.CardList standaloneCard;
        private ExtCoreModels.GhAuthState state = ExtCoreModels.GhAuthState.NOT_INSTALLED;
        private int seq;
        private long lastAt;
        private boolean polling, busy;
        private LinearLayout inlineBox;

        GhAuthController(Context ctx, NativeTheme t, ExtPageView page) {
            this.page = page;
            standaloneRoot = ExtPageHelper.vBox(ctx);
            standaloneRoot.setVisibility(View.GONE);
            header = new PageShellKit.SectionHeader(ctx, t, "ic_github", t.fg, "GitHub", null);
            standaloneCard = new PageShellKit.CardList(ctx, t);
            standaloneBox = ExtPageHelper.vBox(ctx);
            standaloneCard.addRow(standaloneBox);
            standaloneRoot.addView(header);
            standaloneRoot.addView(standaloneCard, new LinearLayout.LayoutParams(MP, WC));
        }

        LinearLayout standaloneRoot() { return standaloneRoot; }
        boolean hasInlineBox() { return inlineBox != null; }
        boolean isPolling() { return polling; }
        void onLeave() { seq++; }
        void clearInlineBox() { inlineBox = null; }
        void hideStandalone() { standaloneRoot.setVisibility(View.GONE); }

        void attachInlineBox(LinearLayout box) {
            inlineBox = box;
            renderInto(box);
        }

        void applyTheme(NativeTheme t) {
            header.setIcon("ic_github", t.fg);
            header.applyTheme(t);
            standaloneCard.applyTheme(t);
            if (!hasInlineBox()) renderCard();
        }

        void resumePollIfActive() {
            if (polling && activeBox() != null) {
                page.schedulePoll("gh", ExtCoreModels.GH_POLL_MS, () -> loadAuth(false));
            }
        }

        void ensurePoll(boolean hadGh) {
            if (inlineBox == null) return;
            if (!hadGh) {
                loadAuth(polling);
            } else if (polling && !page.hasPoll("gh")) {
                page.schedulePoll("gh", ExtCoreModels.GH_POLL_MS, () -> loadAuth(false));
            }
        }

        void loadStandalone() {
            final int mySeq = ++seq;
            page.runIo(() -> {
                NativeExtClient.GhAuthResult r = NativeExtClient.fetchGhAuth(page.appCtx);
                page.postUi(() -> {
                    if (mySeq != seq || !page.visible) return;
                    if (!r.ok() || r.state() == null || !r.state().installed()) {
                        standaloneRoot.setVisibility(View.GONE);
                        return;
                    }
                    state = r.state();
                    lastAt = System.currentTimeMillis();
                    standaloneRoot.setVisibility(View.VISIBLE);
                    renderInto(standaloneBox);
                    page.syncSummaryAndChrome();
                    if (state.job() != null && state.job().isPolling()) {
                        polling = true;
                        page.schedulePoll("gh", ExtCoreModels.GH_POLL_MS, () -> loadAuth(false));
                    }
                });
            }, null);
        }

        void loadAuth(boolean force) {
            if (!page.visible || page.destroyed) return;
            page.cancelPoll("gh");
            long now = System.currentTimeMillis();
            if (!force && !polling && now - lastAt < ExtCoreModels.GH_THROTTLE_MS) return;
            final int mySeq = ++seq;
            lastAt = now;
            page.runIo(() -> {
                NativeExtClient.GhAuthResult r = NativeExtClient.fetchGhAuth(page.appCtx);
                page.postUi(() -> {
                    if (mySeq != seq || !page.visible) return;
                    boolean was = polling;
                    if (!r.ok() || r.state() == null) {
                        if (was && activeBox() != null) page.schedulePoll("gh", ExtCoreModels.GH_POLL_MS, () -> loadAuth(false));
                        return;
                    }
                    state = r.state();
                    ExtCoreModels.GhJob job = state.job();
                    polling = job != null && job.isPolling();
                    if (was && job != null && "done".equals(job.state())) {
                        page.toast(Boolean.TRUE.equals(job.gitOk())
                            ? NativeTheme.t("GitHub 已登录，git 推送已配好")
                            : NativeTheme.t("GitHub 已登录，但 git 凭据没配上，可在终端运行 gh auth setup-git"));
                    }
                    renderCard();
                    if (polling && activeBox() != null) page.schedulePoll("gh", ExtCoreModels.GH_POLL_MS, () -> loadAuth(false));
                });
            }, null);
        }

        void renderCard() {
            LinearLayout box = activeBox();
            if (box != null) renderInto(box);
        }

        private LinearLayout activeBox() {
            return inlineBox != null ? inlineBox : (standaloneRoot.getVisibility() == View.VISIBLE ? standaloneBox : null);
        }

        private void renderInto(LinearLayout box) {
            ExtModulesCompViews.renderGhInto(page.getContext(), page.theme, box, state, busy, new ExtModulesCompViews.GhActions() {
                @Override public void onCopyCode(String code) { if (page.host != null) page.host.copyText("GitHub", code); }
                @Override public void onCopyAndOpen(String code, String url) {
                    if (page.host != null) {
                        page.host.copyText("GitHub", code);
                        if (!url.isEmpty()) page.host.openExternalUrl(url);
                    }
                }
                @Override public void onAction(String action, String user) { runAction(action, user); }
                @Override public void onConfirmLogout(String login) {
                    page.showConfirm(NativeTheme.t("退出"),
                        NativeTheme.f("退出 GitHub 账号 {0}？gh 会删掉它保存的令牌。", login),
                        NativeTheme.t("退出"), "danger", () -> runAction("logout", login));
                }
            });
        }

        private void runAction(String action, String user) {
            if (busy) return;
            busy = true;
            renderCard();
            page.runIo(() -> {
                NativeExtClient.OpResult r = NativeExtClient.ghAction(page.appCtx, action, user);
                page.postUi(() -> {
                    busy = false;
                    if (!r.ok()) page.toast(NativeTheme.f("失败：{0}", r.message()));
                    if ("login".equals(action) && r.ok()) polling = true;
                    loadAuth(true);
                });
            }, () -> { busy = false; renderCard(); });
        }
    }
}

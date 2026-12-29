package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 「存储」分类页 6 类存储卡片（缓存、临时文件、CLI 杂物、会话、程序、其他清理入口）渲染器。 */
final class StorageSettingsCardsHelper {
    private static final int MP = StorageSettingsHelper.MP;
    private static final int WC = StorageSettingsHelper.WC;

    interface Callbacks {
        boolean isCleaning();
        void onClean(String cat, List<String> picks);
        void onToggleTempOpen();
        void onDeleteSelectedTemps();
        void onConfirm(String title, String body, String okLabel, String okVariant, Runnable onOk);
        void onPurgeOrphan(String id);
        void onOpenPage(String page, String sub);
        void onOpenSession(String id, String sub);
        void onSwitchCategory(String catId);
    }

    private StorageSettingsCardsHelper() {}

    static void renderAllCards(
            Context ctx,
            NativeTheme theme,
            LinearLayout cardsBox,
            SettingsOpsModels.StorageReport report,
            boolean cleaning,
            boolean tmpOpen,
            Set<String> tmpPicks,
            Set<String> purgingIds,
            Callbacks cb) {
        addCard(cardsBox, theme, buildCacheCard(ctx, theme, report, cleaning, cb));
        addCard(cardsBox, theme, buildTempCard(ctx, theme, report, cleaning, tmpOpen, tmpPicks, cb));
        addCard(cardsBox, theme, buildJunkCard(ctx, theme, report, cleaning, cb));
        addCard(cardsBox, theme, buildSessionsCard(ctx, theme, report, cb));
        addCard(cardsBox, theme, buildProgramsCard(ctx, theme, report, cb));
        PageShellKit.CardList entries = buildEntriesCard(ctx, theme, report, purgingIds, cb);
        if (entries != null) {
            addCard(cardsBox, theme, entries);
        }
    }

    private static void addCard(LinearLayout cardsBox, NativeTheme theme, PageShellKit.CardList card) {
        cardsBox.addView(card, StorageSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(12)));
    }

    private static PageShellKit.CardList buildCacheCard(
            Context ctx, NativeTheme theme, SettingsOpsModels.StorageReport report, boolean cleaning, Callbacks cb) {
        SettingsOpsModels.StorageCat cat = report.category("cache");
        long bytes = cat != null ? cat.bytes() : 0L;
        List<String> parts = new ArrayList<>();
        if (cat != null) {
            for (SettingsOpsModels.StorageDetailRow r : cat.items()) {
                if (r.bytes() > 0L) {
                    parts.add(StorageSettingsHelper.cacheLabel(r.id()) + " " + SettingsOpsModels.formatBytes(r.bytes()));
                }
            }
        }
        String desc = NativeTheme.f("共 {0}，删了会自动重新下载或重建", SettingsOpsModels.formatBytes(bytes))
            + (parts.isEmpty() ? "" : "\n" + String.join(" · ", parts));
        TextView cleanBtn = StorageSettingsHelper.makeBtn(ctx, theme, NativeTheme.t("立即清理"), "ghost", () -> cb.onClean("cache", null));
        StorageSettingsHelper.setBtnEnabled(cleanBtn, bytes > 0L && !cleaning);
        PageShellKit.CardList card = StorageSettingsHelper.makeCard(ctx, theme);
        card.addRow(StorageSettingsHelper.buildCardHead(ctx, theme, NativeTheme.t("可清理的缓存"), desc, cleanBtn));
        return card;
    }

    private static PageShellKit.CardList buildTempCard(
            Context ctx,
            NativeTheme theme,
            SettingsOpsModels.StorageReport report,
            boolean cleaning,
            boolean tmpOpen,
            Set<String> tmpPicks,
            Callbacks cb) {
        SettingsOpsModels.StorageCat cat = report.category("tmp");
        long bytes = cat != null ? cat.bytes() : 0L;
        long autoBytes = cat != null ? cat.cleanableBytes() : 0L;
        List<SettingsOpsModels.TempPickItem> top = report.tempPicks();
        String desc = NativeTheme.f(
            "共 {0}，其中 7 天没动过的 {1}。包括后台命令的输出、测试和编译留下的临时目录",
            SettingsOpsModels.formatBytes(bytes), SettingsOpsModels.formatBytes(autoBytes));
        PageShellKit.CardList card = StorageSettingsHelper.makeCard(ctx, theme);
        if (top.isEmpty()) {
            card.addRow(StorageSettingsHelper.buildCardHead(ctx, theme, NativeTheme.t("临时文件"), desc));
            return card;
        }
        String toggleText = tmpOpen ? NativeTheme.t("收起") : NativeTheme.f("最大的 {0} 项", top.size());
        TextView toggleBtn = StorageSettingsHelper.makeBtn(ctx, theme, toggleText, "ghost", cb::onToggleTempOpen);
        TextView autoBtn = StorageSettingsHelper.makeBtn(ctx, theme, NativeTheme.t("清理 7 天前的"), "ghost", () -> cb.onClean("tmp", null));
        StorageSettingsHelper.setBtnEnabled(autoBtn, autoBytes > 0L && !cleaning);
        card.addRow(StorageSettingsHelper.buildCardHead(ctx, theme, NativeTheme.t("临时文件"), desc, toggleBtn, autoBtn));
        if (tmpOpen) {
            for (SettingsOpsModels.TempPickItem item : top) {
                card.addRow(buildTempPickRow(ctx, theme, item, cleaning, tmpPicks, cb));
            }
            TextView delBtn = StorageSettingsHelper.makeBtn(ctx, theme, NativeTheme.t("删除勾选的"), "danger", cb::onDeleteSelectedTemps);
            StorageSettingsHelper.setBtnEnabled(delBtn, !cleaning);
            LinearLayout foot = StorageSettingsHelper.vCol(ctx);
            foot.setPadding(0, theme.dp(10), 0, theme.dp(10));
            foot.addView(StorageSettingsHelper.wrapBar(ctx, theme, 0, delBtn));
            card.addRow(foot);
        }
        return card;
    }

    private static View buildTempPickRow(
            Context ctx,
            NativeTheme theme,
            SettingsOpsModels.TempPickItem item,
            boolean cleaning,
            Set<String> tmpPicks,
            Callbacks cb) {
        boolean locked = !item.selectable() || cleaning;
        boolean checked = !locked && tmpPicks.contains(item.rel());
        LinearLayout row = StorageSettingsHelper.hRow(ctx, Gravity.TOP);
        row.setPadding(0, theme.dp(9), 0, theme.dp(9));

        GradientDrawable chkBg = new GradientDrawable();
        TextView chkBox = StorageSettingsHelper.makeTv(ctx, theme, 11.5f, true, theme.tokens.onAccent, false, "");
        chkBox.setGravity(Gravity.CENTER);
        chkBox.setBackground(chkBg);
        StorageSettingsHelper.syncCheckBox(theme, chkBox, chkBg, checked, locked);
        row.addView(chkBox, StorageSettingsHelper.lp(theme.dp(18), theme.dp(18), 0, theme.dp(2), theme.dp(10), 0));

        LinearLayout col = StorageSettingsHelper.vCol(ctx);
        col.addView(
            StorageSettingsHelper.makeTv(ctx, theme, 13f, false, locked ? theme.fgMuted : theme.fg, false, item.rel()),
            new LinearLayout.LayoutParams(MP, WC));
        GeneralDialogsHelper.WrapRow meta = new GeneralDialogsHelper.WrapRow(ctx, theme.dp(6), theme.dp(4));
        meta.setClipChildren(false);
        meta.setClipToPadding(false);
        meta.addView(
            StorageSettingsHelper.makeTv(ctx, theme, 12f, false, theme.fgMuted, true, SettingsOpsModels.formatBytes(item.bytes())),
            new ViewGroup.LayoutParams(WC, WC));
        meta.addView(
            StorageSettingsHelper.makeTv(ctx, theme, 12f, false, theme.fgMuted, false,
                NativeTheme.f("最后改动：{0}", StorageSettingsHelper.relTime(item.newestMs()))),
            new ViewGroup.LayoutParams(WC, WC));
        if (item.inUse()) {
            meta.addView(new PageShellKit.StatusPill(ctx, theme, "warn", NativeTheme.t("正在用"), false), new ViewGroup.LayoutParams(WC, WC));
        } else if (item.active()) {
            meta.addView(new PageShellKit.StatusPill(ctx, theme, "warn", NativeTheme.t("会话在跑"), false), new ViewGroup.LayoutParams(WC, WC));
        } else if (item.auto()) {
            meta.addView(new PageShellKit.StatusPill(ctx, theme, "neutral", NativeTheme.t("7 天没动过"), false), new ViewGroup.LayoutParams(WC, WC));
        }
        col.addView(meta, StorageSettingsHelper.lp(MP, WC, 0, theme.dp(4), 0, 0));
        row.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
        if (!locked) {
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> {
                if (cb.isCleaning()) return;
                boolean next = !tmpPicks.contains(item.rel());
                if (next) tmpPicks.add(item.rel());
                else tmpPicks.remove(item.rel());
                StorageSettingsHelper.syncCheckBox(theme, chkBox, chkBg, next, false);
            });
        }
        return row;
    }

    private static PageShellKit.CardList buildJunkCard(
            Context ctx, NativeTheme theme, SettingsOpsModels.StorageReport report, boolean cleaning, Callbacks cb) {
        SettingsOpsModels.StorageCat jk = report.category("junk");
        long bytes = jk != null ? jk.bytes() : 0L;
        long autoBytes = jk != null ? jk.cleanableBytes() : 0L;
        int autoCount = jk != null ? jk.cleanableCount() : 0;
        String desc = NativeTheme.isCodex()
            ? NativeTheme.f("调试日志与分片缓存，共 {0}；可清的 {1} 项 {2}（30 天前的）",
                SettingsOpsModels.formatBytes(bytes), autoCount, SettingsOpsModels.formatBytes(autoBytes))
            : NativeTheme.f("调试日志、shell 快照、MCP 日志、.claude.json 的备份，共 {0}；可清的 {1} 项 {2}（30 天前的，备份留最新 5 份）",
                SettingsOpsModels.formatBytes(bytes), autoCount, SettingsOpsModels.formatBytes(autoBytes));
        String junkTitle = NativeTheme.isCodex() ? NativeTheme.t("Codex CLI 杂物") : NativeTheme.t("Antigravity CLI 杂物");
        TextView cleanBtn = StorageSettingsHelper.makeBtn(ctx, theme, NativeTheme.t("立即清理"), "ghost",
            () -> cb.onConfirm(junkTitle, desc, NativeTheme.t("立即清理"), "danger", () -> cb.onClean("junk", null)));
        StorageSettingsHelper.setBtnEnabled(cleanBtn, autoBytes > 0L && !cleaning);
        PageShellKit.CardList card = StorageSettingsHelper.makeCard(ctx, theme);
        card.addRow(StorageSettingsHelper.buildCardHead(ctx, theme, junkTitle, desc, cleanBtn));
        return card;
    }

    private static PageShellKit.CardList buildSessionsCard(
            Context ctx, NativeTheme theme, SettingsOpsModels.StorageReport report, Callbacks cb) {
        SettingsOpsModels.StorageCat ss = report.category("sessions");
        long bytes = ss != null ? ss.bytes() : 0L;
        int count = ss != null ? ss.count() : report.topSessions().size();
        String desc = NativeTheme.f("{0} 个，共 {1}。会话永不自动删除；要删请在会话列表里删，删了先进回收站",
            count, SettingsOpsModels.formatBytes(bytes));
        PageShellKit.CardList card = StorageSettingsHelper.makeCard(ctx, theme);
        TextView openAllBtn = StorageSettingsHelper.makeBtn(ctx, theme, UiCopy.open(), "ghost", () -> cb.onOpenPage("sessions", ""));
        card.addRow(StorageSettingsHelper.buildCardHead(ctx, theme, NativeTheme.t("会话"), desc, openAllBtn));
        for (SettingsOpsModels.TopSessionItem s : report.topSessions()) {
            TextView openBtn = StorageSettingsHelper.makeBtn(ctx, theme, UiCopy.open(), "ghost", () -> cb.onOpenSession(s.id(), ""));
            View row = StorageSettingsHelper.buildItemRow(ctx, theme, s.displayTitle(), SettingsOpsModels.formatBytes(s.bytes()), true, openBtn);
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> cb.onOpenSession(s.id(), ""));
            card.addRow(row);
        }
        return card;
    }

    private static PageShellKit.CardList buildProgramsCard(
            Context ctx, NativeTheme theme, SettingsOpsModels.StorageReport report, Callbacks cb) {
        SettingsOpsModels.StorageCat pg = report.category("programs");
        PageShellKit.CardList card = StorageSettingsHelper.makeCard(ctx, theme);
        TextView extBtn = StorageSettingsHelper.makeBtn(ctx, theme, NativeTheme.t("打开可选组件"), "ghost", () -> cb.onOpenPage("ext", "comp"));
        card.addRow(StorageSettingsHelper.buildCardHead(ctx, theme, NativeTheme.t("程序和你的文件"), NativeTheme.t("只显示大小，这里不删"), extBtn));
        if (pg != null) {
            for (SettingsOpsModels.StorageDetailRow r : pg.items()) {
                boolean isPkg = "pkg".equals(r.kind());
                String meta = SettingsOpsModels.formatBytesOrDash(r.bytes()) + (isPkg ? (" · pkg uninstall " + r.id()) : "");
                card.addRow(StorageSettingsHelper.buildItemRow(ctx, theme, StorageSettingsHelper.programRowTitle(r), meta, !isPkg, null));
            }
        }
        return card;
    }

    private static PageShellKit.CardList buildEntriesCard(
            Context ctx,
            NativeTheme theme,
            SettingsOpsModels.StorageReport report,
            Set<String> purgingIds,
            Callbacks cb) {
        boolean hasTrash = report.trashBytes() >= 0L;
        boolean hasUsage = report.usageBytes() >= 0L;
        List<SettingsOpsModels.OrphanCompItem> orphans = report.orphanComponents();
        if (!hasTrash && !hasUsage && orphans.isEmpty()) return null;
        PageShellKit.CardList card = StorageSettingsHelper.makeCard(ctx, theme);
        card.addRow(StorageSettingsHelper.buildCardHead(ctx, theme, NativeTheme.t("其他清理入口"), ""));
        if (hasTrash) {
            String trashMeta = NativeTheme.f("{0} 个，{1}；放满 30 天自动清掉",
                report.trashCount(), SettingsOpsModels.formatBytes(report.trashBytes()));
            TextView trashBtn = StorageSettingsHelper.makeBtn(ctx, theme, UiCopy.open(), "ghost", () -> cb.onOpenPage("sessions", "trash"));
            card.addRow(StorageSettingsHelper.buildItemRow(ctx, theme, NativeTheme.t("会话回收站"), trashMeta, false, trashBtn));
        }
        for (SettingsOpsModels.OrphanCompItem oc : orphans) {
            String title = NativeTheme.f("组件的运行数据（{0}）", oc.id());
            String confirmBody = NativeTheme.f("删掉 {0} 留下的运行数据？以后再装要重新下载。", oc.id());
            TextView delBtn = StorageSettingsHelper.makeBtn(ctx, theme, UiCopy.delete(), "danger",
                () -> cb.onConfirm(title, confirmBody, UiCopy.delete(), "danger", () -> cb.onPurgeOrphan(oc.id())));
            StorageSettingsHelper.setBtnEnabled(delBtn, !purgingIds.contains(oc.id()));
            String meta = NativeTheme.f("卸掉的组件 {0} 留下的运行数据", oc.id()) + " · " + SettingsOpsModels.formatBytes(oc.bytes());
            card.addRow(StorageSettingsHelper.buildItemRow(ctx, theme, title, meta, false, delBtn));
        }
        if (hasUsage) {
            TextView usageBtn = StorageSettingsHelper.makeBtn(ctx, theme, UiCopy.open(), "ghost", () -> cb.onSwitchCategory("usage"));
            card.addRow(StorageSettingsHelper.buildItemRow(
                ctx, theme, NativeTheme.t("用量统计"), SettingsOpsModels.formatBytes(report.usageBytes()), true, usageBtn));
        }
        return card;
    }
}

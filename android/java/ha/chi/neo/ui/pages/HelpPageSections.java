package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.HelpDocModel;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 帮助页交流群/二维码控制器与目录(TOC)/滚动联动辅助（从 HelpPageView 拆分，保持单文件 <= 450 行）。 */
final class HelpPageSections {
    private static final int MP = HelpPageHelper.MP;
    private static final int WC = HelpPageHelper.WC;

    record SectionSlot(String id, String slug, String title, String searchText, View view, View divider) {}
    record WideTocRow(String id, View row, View bar, TextView label) {}

    private HelpPageSections() {}

    static List<PageShellKit.SubnavStrip.TabSpec> rebuildTocAndFilter(
        Context ctx,
        NativeTheme theme,
        List<SectionSlot> sectionSlots,
        LinearLayout wideTocCol,
        List<WideTocRow> wideTocRows,
        String query,
        Consumer<String> onSelectSection
    ) {
        String q = query.toLowerCase(Locale.ROOT);
        boolean filtering = !q.isEmpty();
        List<PageShellKit.SubnavStrip.TabSpec> tabs = new ArrayList<>();
        wideTocCol.removeAllViews();
        wideTocRows.clear();
        int visibleCount = 0;
        for (SectionSlot slot : sectionSlots) {
            boolean show = !filtering || slot.searchText().contains(q);
            slot.view().setVisibility(show ? View.VISIBLE : View.GONE);
            if (slot.divider() != null) {
                slot.divider().setVisibility(show && visibleCount > 0 ? View.VISIBLE : View.GONE);
            }
            if (!show) continue;
            visibleCount++;
            tabs.add(new PageShellKit.SubnavStrip.TabSpec(slot.id(), slot.title(), -1));
            LinearLayout row = HelpPageHelper.box(ctx, LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setClickable(true);
            row.setFocusable(true);
            row.setPadding(0, theme.dp(6), theme.dp(8), theme.dp(6));
            View bar = new View(ctx);
            row.addView(bar, HelpPageHelper.llp(theme.dp(2), theme.dp(18), 0, 0, theme.dp(10), 0));
            TextView tv = HelpPageHelper.makeTv(ctx, theme, 13f, false, theme.tokens.fg3Decor, slot.title());
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
            row.setOnClickListener(v -> onSelectSection.accept(slot.id()));
            wideTocCol.addView(row, HelpPageHelper.lp(MP, WC));
            wideTocRows.add(new WideTocRow(slot.id(), row, bar, tv));
        }
        return tabs;
    }

    static String computeNextActiveSection(
        NativeTheme theme,
        ScrollView contentScroll,
        LinearLayout contentCol,
        List<SectionSlot> sectionSlots,
        List<SectionSlot> spyVisibleBuf,
        int[][] spyTopsHolder,
        String tocPinId
    ) {
        spyVisibleBuf.clear();
        for (int i = 0, n = sectionSlots.size(); i < n; i++) {
            SectionSlot s = sectionSlots.get(i);
            if (s.view().getVisibility() == View.VISIBLE) spyVisibleBuf.add(s);
        }
        int visCount = spyVisibleBuf.size();
        if (visCount == 0) return "";
        if (spyTopsHolder[0].length != visCount) spyTopsHolder[0] = new int[visCount];
        int[] tops = spyTopsHolder[0];
        for (int i = 0; i < visCount; i++) tops[i] = spyVisibleBuf.get(i).view().getTop();
        int sy = contentScroll.getScrollY();
        boolean atBottom = contentScroll.getHeight() > 0
            && sy + contentScroll.getHeight() >= contentCol.getHeight() - theme.dp(6);
        int idx = HelpDocModel.activeSectionIndex(sy, tops, theme.dp(40), atBottom);
        String nextId = idx >= 0 && idx < visCount ? spyVisibleBuf.get(idx).id() : spyVisibleBuf.get(0).id();
        if (!tocPinId.isEmpty()) {
            for (int i = 0; i < visCount; i++) {
                if (spyVisibleBuf.get(i).id().equals(tocPinId)) {
                    nextId = tocPinId;
                    break;
                }
            }
        }
        return nextId;
    }

    static void highlightWideToc(
        NativeTheme theme,
        ScrollView wideTocScroll,
        List<WideTocRow> wideTocRows,
        String activeId
    ) {
        for (int i = 0, n = wideTocRows.size(); i < n; i++) {
            WideTocRow r = wideTocRows.get(i);
            boolean on = r.id().equals(activeId);
            r.bar().setBackgroundColor(on ? theme.accent : 0);
            r.label().setTextColor(on ? theme.fg : theme.tokens.fg3Decor);
            r.label().setTypeface(on ? theme.uiBoldTypeface : theme.uiTypeface);
            if (on && wideTocScroll.getHeight() > 0) {
                wideTocScroll.smoothScrollTo(0, Math.max(0, r.row().getTop() - wideTocScroll.getHeight() / 2));
            }
        }
    }

    static SectionSlot findSlotByAnchor(List<SectionSlot> slots, String anchor) {
        String q = anchor.trim().toLowerCase(Locale.ROOT);
        if (q.startsWith("#")) q = q.substring(1).trim();
        for (int i = 0, n = slots.size(); i < n; i++) {
            SectionSlot s = slots.get(i);
            if (s.id().equalsIgnoreCase(q) || s.slug().equalsIgnoreCase(q) || s.title().equalsIgnoreCase(q)) {
                return s;
            }
        }
        return null;
    }

    static SectionSlot findVisibleSlotById(List<SectionSlot> slots, String id) {
        for (int i = 0, n = slots.size(); i < n; i++) {
            SectionSlot s = slots.get(i);
            if (s.id().equals(id) && s.view().getVisibility() == View.VISIBLE) return s;
        }
        return null;
    }

    static final class CommunityController {
        private final CenterPageHost host;
        private final Handler mainHandler;
        private final ExecutorService ioExec;
        private final BooleanSupplier isDestroyed;
        private boolean qrVisible;
        private boolean qrLoading;
        private ImageView qqQrImage;
        private TextView qqQrBtn;
        private Bitmap qqQrBitmap;
        private final AtomicReference<Bitmap> inflightQrBitmap = new AtomicReference<>();

        CommunityController(
            CenterPageHost host,
            Handler mainHandler,
            ExecutorService ioExec,
            BooleanSupplier isDestroyed
        ) {
            this.host = host;
            this.mainHandler = mainHandler;
            this.ioExec = ioExec;
            this.isDestroyed = isDestroyed;
        }

        void clearViewRefs() {
            if (qqQrImage != null) {
                qqQrImage.setImageDrawable(null);
                qqQrImage = null;
            }
            qqQrBtn = null;
        }

        private static void recycleSafe(Bitmap b) {
            if (b != null && !b.isRecycled()) b.recycle();
        }

        void destroy() {
            clearViewRefs();
            recycleSafe(inflightQrBitmap.getAndSet(null));
            Bitmap prev = qqQrBitmap;
            qqQrBitmap = null;
            recycleSafe(prev);
        }

        SectionSlot addSection(Context ctx, NativeTheme theme, LinearLayout contentCol, boolean hasPrevious, boolean wideMode) {
            boolean codex = NativeTheme.isCodex();
            String repo = HelpDocModel.communityRepo(codex);
            String title = NativeTheme.t(codex ? "社区与参与" : "交流群与参与");
            View div = hasPrevious ? HelpPageHelper.makeDivider(ctx, theme) : null;
            LinearLayout sec = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
            sec.addView(
                HelpPageHelper.makeTv(ctx, theme, 17f, true, theme.fg, title),
                HelpPageHelper.llp(MP, WC, 0, theme.dp(16), 0, theme.dp(10)));
            LinearLayout card = HelpPageHelper.box(ctx, LinearLayout.VERTICAL);
            PageShellKit.applyCardChrome(card, theme, new GradientDrawable(), 14, 12);
            if (!codex) addQqBlock(ctx, theme, card, wideMode);

            String p1 = NativeTheme.t(codex
                ? "提交 Bug 建议走「设置 → 到 GitHub 反馈」（自动附带机型与自检信息）。"
                : "日常交流欢迎进群；提交 Bug 建议走「设置 → 到 GitHub 反馈」（自动附带机型与自检信息）。");
            String p2 = NativeTheme.t("欢迎参与翻译、测试、文档与开发，详见仓库贡献指南。");
            card.addView(
                HelpPageHelper.makeTv(ctx, theme, 13.5f, false, theme.fgSub, p1),
                HelpPageHelper.llp(MP, WC, 0, codex ? 0 : theme.dp(10), 0, theme.dp(6)));
            card.addView(
                HelpPageHelper.makeTv(ctx, theme, 13.5f, false, theme.fgSub, p2),
                HelpPageHelper.llp(MP, WC, 0, 0, 0, theme.dp(10)));
            TextView fbBtn = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("到 GitHub 反馈"), "primary", true, () -> {
                if (host != null) host.openSettings("trouble", true, false);
            });
            card.addView(fbBtn, HelpPageHelper.llp(WC, WC, 0, 0, 0, theme.dp(8)));

            LinearLayout links = HelpPageHelper.box(ctx, LinearLayout.HORIZONTAL);
            links.setGravity(Gravity.CENTER_VERTICAL);
            if (!codex) {
                links.addView(HelpPageHelper.makeLinkTv(ctx, theme, NativeTheme.t("机型打卡"), HelpDocModel.COMMUNITY_CHECKIN, host));
                links.addView(HelpPageHelper.makeTv(ctx, theme, 13f, false, theme.tokens.fg3Decor, " · "));
            }
            links.addView(HelpPageHelper.makeLinkTv(ctx, theme, NativeTheme.t("讨论区"), repo + "/discussions", host));
            links.addView(HelpPageHelper.makeTv(ctx, theme, 13f, false, theme.tokens.fg3Decor, " · "));
            links.addView(HelpPageHelper.makeLinkTv(ctx, theme, NativeTheme.t("反馈问题"), repo + "/issues", host));
            links.addView(HelpPageHelper.makeTv(ctx, theme, 13f, false, theme.tokens.fg3Decor, " · "));
            links.addView(HelpPageHelper.makeLinkTv(ctx, theme, NativeTheme.t("参与开发"), HelpDocModel.contributingUrl(NativeHostBridge.lang(), codex), host));
            card.addView(HelpPageHelper.wrapHScroll(ctx, links), HelpPageHelper.lp(MP, WC));
            sec.addView(card, HelpPageHelper.lp(MP, WC));
            if (div != null) contentCol.addView(div);
            contentCol.addView(sec, HelpPageHelper.llp(MP, WC, 0, 0, 0, theme.dp(8)));
            String sTxt = (title + (codex ? " " : " qq " + HelpDocModel.COMMUNITY_QQ + " ") + "github " + p1 + " " + p2)
                .toLowerCase(Locale.ROOT);
            return new SectionSlot(HelpDocModel.COMMUNITY_SECTION_ID, HelpDocModel.COMMUNITY_SECTION_ID, title, sTxt, sec, div);
        }

        private void addQqBlock(Context ctx, NativeTheme theme, LinearLayout card, boolean wideMode) {
            TextView qqLabel = HelpPageHelper.makeTv(ctx, theme, 14f, false, theme.fgSub, NativeTheme.t("QQ 交流群"));
            qqLabel.setSingleLine(true);
            TextView qqNum = HelpPageHelper.makeTv(ctx, theme, 16f, true, theme.fg, HelpDocModel.COMMUNITY_QQ);
            qqNum.setSingleLine(true);
            qqNum.setTypeface(theme.monoTypeface);
            qqNum.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            qqNum.setContentDescription(NativeTheme.t("点一下复制群号"));
            qqNum.setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(4));
            qqNum.setClickable(true);
            qqNum.setFocusable(true);
            GradientDrawable numBg = new GradientDrawable();
            numBg.setColor(theme.tokens.bg3);
            numBg.setCornerRadius(theme.dpF(9f));
            numBg.setStroke(theme.borderPx(1f), theme.border);
            qqNum.setBackground(numBg);
            qqNum.setOnClickListener(v -> {
                if (host != null) host.copyText(NativeTheme.t("QQ 交流群"), HelpDocModel.COMMUNITY_QQ);
            });
            qqQrBtn = PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t(qrVisible ? "收起二维码" : "二维码"), "ghost", true, () -> toggleQr(ctx));
            qqQrBtn.setVisibility(HelpPageHelper.hasQrAsset(ctx) ? View.VISIBLE : View.GONE);
            LinearLayout qqRow = HelpPageHelper.box(ctx, LinearLayout.HORIZONTAL);
            qqRow.setGravity(Gravity.CENTER_VERTICAL);
            if (wideMode) {
                qqRow.addView(qqLabel, HelpPageHelper.llp(WC, WC, 0, 0, theme.dp(10), 0));
            } else {
                card.addView(qqLabel, HelpPageHelper.llp(MP, WC, 0, 0, 0, theme.dp(6)));
            }
            qqRow.addView(qqNum, HelpPageHelper.llp(WC, WC, 0, 0, theme.dp(8), 0));
            qqRow.addView(qqQrBtn, HelpPageHelper.lp(WC, WC));
            card.addView(HelpPageHelper.wrapHScroll(ctx, qqRow), HelpPageHelper.lp(MP, WC));

            qqQrImage = new ImageView(ctx);
            qqQrImage.setAdjustViewBounds(true);
            qqQrImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
            qqQrImage.setMaxWidth(theme.dp(240));
            qqQrImage.setMaxHeight(theme.dp(240));
            qqQrImage.setContentDescription(NativeTheme.t("QQ 交流群二维码"));
            qqQrImage.setVisibility(qrVisible ? View.VISIBLE : View.GONE);
            if (qqQrBitmap != null && !qqQrBitmap.isRecycled()) qqQrImage.setImageBitmap(qqQrBitmap);
            card.addView(qqQrImage, HelpPageHelper.llp(theme.dp(220), WC, 0, theme.dp(10), 0, theme.dp(4)));
        }

        private void resetQrFailed(boolean toast) {
            qrVisible = false;
            if (qqQrImage != null) qqQrImage.setVisibility(View.GONE);
            if (qqQrBtn != null) qqQrBtn.setText(NativeTheme.t("二维码"));
            if (toast && host != null) host.toast(NativeTheme.f("图片加载失败：{0}", NativeTheme.t("QQ 交流群二维码")));
        }

        private void toggleQr(Context ctx) {
            if (isDestroyed.getAsBoolean()) return;
            qrVisible = !qrVisible;
            if (qqQrBtn != null) qqQrBtn.setText(NativeTheme.t(qrVisible ? "收起二维码" : "二维码"));
            if (qqQrImage != null) qqQrImage.setVisibility(qrVisible ? View.VISIBLE : View.GONE);
            if (!qrVisible || (qqQrBitmap != null && !qqQrBitmap.isRecycled()) || qrLoading) return;
            qrLoading = true;
            final Context appCtx = ctx.getApplicationContext();
            try {
                ioExec.execute(() -> {
                    Bitmap bmp = null;
                    try (InputStream in = appCtx.getAssets().open(HelpDocModel.QQ_QR_ASSET)) {
                        bmp = BitmapFactory.decodeStream(in);
                    } catch (Exception ignored) { /* 二维码资产缺失或解码失败时由主线程回退状态并提示 */ }
                    final Bitmap posted = bmp;
                    recycleSafe(inflightQrBitmap.getAndSet(posted));
                    if (isDestroyed.getAsBoolean()) {
                        if (posted != null && inflightQrBitmap.compareAndSet(posted, null)) recycleSafe(posted);
                        return;
                    }
                    if (!mainHandler.post(() -> {
                        qrLoading = false;
                        if (posted != null && !inflightQrBitmap.compareAndSet(posted, null)) return;
                        if (isDestroyed.getAsBoolean()) {
                            recycleSafe(posted);
                            return;
                        }
                        if (posted != null) {
                            Bitmap prev = qqQrBitmap;
                            qqQrBitmap = posted;
                            if (qqQrImage != null) {
                                qqQrImage.setImageBitmap(posted);
                                qqQrImage.setVisibility(qrVisible ? View.VISIBLE : View.GONE);
                            }
                            if (prev != posted) recycleSafe(prev);
                        } else {
                            resetQrFailed(true);
                        }
                    })) {
                        if (posted != null && inflightQrBitmap.compareAndSet(posted, null)) recycleSafe(posted);
                    }
                });
            } catch (RejectedExecutionException ignored) {
                qrLoading = false;
                resetQrFailed(false);
                /* 视图已销毁或线程池已关闭 */
            }
        }
    }
}

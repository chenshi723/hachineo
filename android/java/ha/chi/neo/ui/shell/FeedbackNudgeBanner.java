package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.FeedbackNudgePolicy;
import ha.chi.neo.ui.model.HelpDocModel;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

/**
 * 第 3 轮任务完成后的一次性非阻塞轻反馈卡（挂在 listHost 顶部，与维护公告互斥）：
 * - 零弹窗、零遥测，仅用本地 SharedPreferences("ui") 记录完成轮次与永久关闭标记；
 * - 用户点击任一按钮（去打卡反馈 / QQ 交流群 / 不再提示 / ×）后永久关闭。
 */
final class FeedbackNudgeBanner {
    private static final String PREF_UI = "ui";

    private final Activity act;
    private final LinearLayout card;
    private final TextView titleTv;
    private final ImageView closeBtn;
    private final TextView bodyTv;
    private final TextView muteBtn;
    private final TextView groupBtn;
    private final TextView checkinBtn;
    private final GradientDrawable cardBg = new GradientDrawable();
    private final GradientDrawable groupBg = new GradientDrawable();
    private final GradientDrawable checkinBg = new GradientDrawable();

    private NativeTheme theme;
    private Runnable onOpenCommunity;
    private int completedTurns;
    private boolean dismissed;
    private String lastCountedRunKey = "";

    FeedbackNudgeBanner(Activity act, NativeTheme theme, FrameLayout listHost) {
        this.act = act;
        this.theme = theme;
        loadPrefs();

        card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10));
        card.setBackground(cardBg);
        card.setVisibility(View.GONE);

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        titleTv = new TextView(act);
        titleTv.setIncludeFontPadding(false);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        closeBtn = new ImageView(act);
        int cp = theme.dp(5);
        closeBtn.setPadding(cp, cp, cp, cp);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setOnClickListener(v -> dismissPermanently());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(theme.dp(26), theme.dp(26));
        clp.setMarginStart(theme.dp(8));
        head.addView(closeBtn, clp);
        card.addView(head, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        bodyTv = new TextView(act);
        bodyTv.setIncludeFontPadding(false);
        bodyTv.setMaxLines(3);
        bodyTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = theme.dp(4);
        card.addView(bodyTv, blp);

        HorizontalScrollView scroll = new HorizontalScrollView(act);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setFillViewport(true);
        LinearLayout actions = new LinearLayout(act);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        muteBtn = makeActionTv(theme.dp(8), theme.dp(5), this::dismissPermanently);
        actions.addView(muteBtn);

        groupBtn = makeActionTv(theme.dp(11), theme.dp(5), () -> {
            dismissPermanently();
            if (onOpenCommunity != null) onOpenCommunity.run();
        });
        groupBtn.setBackground(groupBg);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.setMarginStart(theme.dp(8));
        actions.addView(groupBtn, glp);

        checkinBtn = makeActionTv(theme.dp(12), theme.dp(5), () -> {
            dismissPermanently();
            NativeWhatsNewBlocksHelper.openExternalLink(act, HelpDocModel.COMMUNITY_CHECKIN);
        });
        checkinBtn.setBackground(checkinBg);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        klp.setMarginStart(theme.dp(8));
        actions.addView(checkinBtn, klp);

        scroll.addView(actions, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = theme.dp(8);
        card.addView(scroll, alp);

        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        flp.setMargins(theme.dp(14), theme.dp(10), theme.dp(14), 0);
        listHost.addView(card, flp);
        applyTheme(theme);
    }

    private TextView makeActionTv(int padH, int padV, Runnable onClick) {
        TextView tv = new TextView(act);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        tv.setPadding(padH, padV, padH, padV);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private void loadPrefs() {
        try {
            SharedPreferences sp = act.getSharedPreferences(PREF_UI, Context.MODE_PRIVATE);
            completedTurns = Math.max(0, sp.getInt(FeedbackNudgePolicy.PREF_TURNS, 0));
            dismissed = sp.getBoolean(FeedbackNudgePolicy.PREF_DISMISSED, false);
        } catch (RuntimeException ignored) { /* 桩环境或存储异常时回退默认隐藏 */ }
    }

    private void savePrefs() {
        try {
            act.getSharedPreferences(PREF_UI, Context.MODE_PRIVATE).edit()
                .putInt(FeedbackNudgePolicy.PREF_TURNS, completedTurns)
                .putBoolean(FeedbackNudgePolicy.PREF_DISMISSED, dismissed)
                .apply();
        } catch (RuntimeException ignored) { /* 桩环境或存储异常时忽略持久化 */ }
    }

    void setOnOpenCommunity(Runnable onOpenCommunity) { this.onOpenCommunity = onOpenCommunity; }

    void applyInsets(int leftPad, int rightPad) {
        if (card.getLayoutParams() instanceof FrameLayout.LayoutParams flp) {
            int nl = leftPad + theme.dp(14), nr = rightPad + theme.dp(14);
            if (flp.leftMargin != nl || flp.rightMargin != nr) {
                flp.leftMargin = nl;
                flp.rightMargin = nr;
                card.setLayoutParams(flp);
            }
        }
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        float r = theme.dpF(theme.tokens.rules.isSoftTonal() ? 16f : 12f);
        float br = theme.dpF(theme.tokens.rules.isSoftTonal() ? 999f : 8f);
        cardBg.setColor(theme.tokens.bg2);
        cardBg.setCornerRadius(r);
        cardBg.setStroke(theme.borderPx(1f), theme.tokens.borderSubtle);
        titleTv.setText(NativeTheme.t("用得顺手吗？花 10 秒留句反馈"));
        titleTv.setTextColor(theme.fg);
        titleTv.setTypeface(theme.uiBoldTypeface);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
        closeBtn.setContentDescription(NativeTheme.t("关闭"));
        ThemeIcons.applyTo(closeBtn, "ic_close", theme.fgSub);
        bodyTv.setText(NativeTheme.f("每一条真实体验或吐槽都会影响下一版，也可以进 QQ 群 {0} 交流。", HelpDocModel.COMMUNITY_QQ));
        bodyTv.setTextColor(theme.fgSub);
        bodyTv.setTypeface(theme.uiTypeface);
        bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        muteBtn.setText(NativeTheme.t("不再提示"));
        muteBtn.setTextColor(theme.fgSub);
        muteBtn.setTypeface(theme.uiTypeface);
        muteBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        groupBg.setColor(Color.TRANSPARENT);
        groupBg.setCornerRadius(br);
        groupBg.setStroke(theme.borderPx(1f), theme.tokens.borderSubtle);
        groupBtn.setText(NativeTheme.t("QQ 交流群"));
        groupBtn.setTextColor(theme.fg);
        groupBtn.setTypeface(theme.uiTypeface);
        groupBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        checkinBg.setColor(theme.tokens.accentBtn);
        checkinBg.setCornerRadius(br);
        checkinBtn.setText(NativeTheme.t("去打卡反馈"));
        checkinBtn.setTextColor(theme.tokens.onAccent);
        checkinBtn.setTypeface(theme.uiBoldTypeface);
        checkinBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
    }

    void onRunEnded(String kind, boolean aborted, String runId, ChatState s, boolean hasActiveNotice, boolean hasPendingPerm) {
        if (dismissed || !FeedbackNudgePolicy.isCompletedRunEvent(kind, aborted)) return;
        int next = FeedbackNudgePolicy.nextTurnCount(completedTurns, dismissed, runId, lastCountedRunKey);
        if (next != completedTurns) {
            completedTurns = next;
            if (runId != null && !runId.isEmpty()) lastCountedRunKey = runId;
            savePrefs();
        }
        syncVisibility(s, hasActiveNotice, hasPendingPerm);
    }

    void syncVisibility(ChatState s, boolean hasActiveNotice, boolean hasPendingPerm) {
        boolean blank = s == null || s.isBlankNewConversation() || s.blocks().isEmpty();
        boolean hasTopBanner = s != null && (!s.error().isEmpty() || s.loadingOlder());
        boolean show = FeedbackNudgePolicy.shouldShow(
            completedTurns, dismissed, hasActiveNotice, hasTopBanner,
            blank, s != null && s.loadingInitial(), s != null && s.liveStreaming(), hasPendingPerm);
        int vis = show ? View.VISIBLE : View.GONE;
        if (card.getVisibility() != vis) card.setVisibility(vis);
    }

    private void dismissPermanently() {
        dismissed = true;
        savePrefs();
        card.setVisibility(View.GONE);
    }
}

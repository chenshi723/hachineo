package ha.chi.neo.ui.composer;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Pair;
import android.util.TypedValue;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;

import androidx.core.view.ContentInfoCompat;
import androidx.core.view.ViewCompat;

import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.ArrayList;
import java.util.List;

/**
 * 底部输入主胶囊栏（承载 ＋、EditText、插话⚡、发送/停止矢量图标按钮与 144Hz StyleState 着色）。
 */
public final class ComposerPillBar extends LinearLayout {
    public static final String[] RECEIVE_CONTENT_MIME_TYPES = { "image/*", "video/*", "audio/*", "application/*" };
    interface Listener {
        void onPlusClicked();
        void onInterjectClicked();
        void onSendOrStopClicked();
        void onCtrlEnterPressed();
        void onUserTextEdited(String text);
        default void onReceiveContentUris(List<Uri> uris) {}
    }

    public static boolean isEnterToSend(String enterKeyPref) {
        return !"newline".equals(enterKeyPref);
    }

    public static boolean shouldSendOnEnterKey(String enterKeyPref, boolean ctrlPressed, boolean shiftPressed) {
        if (shiftPressed) return false;
        return isEnterToSend(enterKeyPref) || ctrlPressed;
    }

    public static int imeOptionsForEnterKey(String enterKeyPref) {
        return EditorInfo.IME_FLAG_NO_EXTRACT_UI
            | (isEnterToSend(enterKeyPref) ? EditorInfo.IME_ACTION_SEND : EditorInfo.IME_FLAG_NO_ENTER_ACTION);
    }

    public static int rawInputTypeForEnterKey(String enterKeyPref) {
        int base = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        return isEnterToSend(enterKeyPref) ? base : (base | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
    }

    public static boolean shouldSendOnEditorAction(
            String enterKeyPref, int actionId, boolean keyDown, boolean ctrlPressed, boolean shiftPressed) {
        if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
            return keyDown && isEnterToSend(enterKeyPref);
        }
        return actionId == EditorInfo.IME_NULL
            && keyDown && shouldSendOnEnterKey(enterKeyPref, ctrlPressed, shiftPressed);
    }

    private final Context ctx;
    private final Listener listener;
    private NativeTheme theme;

    private final ImageView plusBtn;
    private final EditText inputEdit;
    private final ImageView interjectBtn;
    private final ImageView sendStopBtn;

    private final ComposerShadowDrawable containerBg = new ComposerShadowDrawable();
    private final GradientDrawable interjectBg = new GradientDrawable();
    private final ComposerShadowDrawable sendStopBg = new ComposerShadowDrawable();

    private boolean suppressTextWatch;
    private String enterKeyPref = "send";
    private NativeTheme lastTheme;
    private float lastBodySp = -1f;
    private float lastFontScale = -1f;
    private boolean lastUseSerif;
    private String lastFontTag = "";
    private NativeTheme lastBtnTheme;
    private boolean lastBusy;
    private boolean lastHasDraft;
    private boolean btnStyleInit;

    ComposerPillBar(Context ctx, NativeTheme theme, Listener listener) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.listener = listener;
        setOrientation(HORIZONTAL);
        setGravity(Gravity.BOTTOM);
        setClipToPadding(false);
        setClipChildren(false);
        setPadding(theme.dp(8), theme.dp(6), theme.dp(6), theme.dp(6));
        setBackground(containerBg);

        plusBtn = makeIconBtn(NativeTheme.t("添加附件"), 32, 7);
        plusBtn.setOnClickListener(v -> { if (this.listener != null) this.listener.onPlusClicked(); });
        LayoutParams plp = new LayoutParams(theme.dp(32), theme.dp(32));
        plp.bottomMargin = theme.dp(4);
        plp.rightMargin = theme.dp(6);
        addView(plusBtn, plp);

        inputEdit = new EditText(ctx) {
            @Override public boolean onTextContextMenuItem(int id) {
                int target = id == android.R.id.paste ? android.R.id.pasteAsPlainText : id;
                return super.onTextContextMenuItem(target);
            }
        };
        inputEdit.setBackground(null);
        inputEdit.setHint(NativeTheme.t("输入 / 调用技能和命令"));
        inputEdit.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        inputEdit.setMinLines(1);
        inputEdit.setMaxLines(5);
        inputEdit.setMinHeight(0);
        inputEdit.setMinWidth(theme.dp(48));
        inputEdit.setIncludeFontPadding(false);
        inputEdit.setHorizontallyScrolling(false);
        inputEdit.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        inputEdit.setPadding(theme.dp(4), theme.dp(8), theme.dp(4), theme.dp(8));
        applyEnterKeyMode(false);
        addView(inputEdit, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        interjectBtn = makeIconBtn(NativeTheme.t("插话"), 34, 8);
        interjectBtn.setBackground(interjectBg);
        interjectBtn.setVisibility(GONE);
        interjectBtn.setOnClickListener(v -> { if (this.listener != null) this.listener.onInterjectClicked(); });
        LayoutParams ilp = new LayoutParams(theme.dp(34), theme.dp(34));
        ilp.leftMargin = theme.dp(4);
        ilp.bottomMargin = theme.dp(3);
        addView(interjectBtn, ilp);

        sendStopBtn = makeIconBtn(NativeTheme.t("发送"), 40, 10);
        sendStopBtn.setBackground(sendStopBg);
        sendStopBtn.setOnClickListener(v -> { if (this.listener != null) this.listener.onSendOrStopClicked(); });
        LayoutParams slp = new LayoutParams(theme.dp(40), theme.dp(40));
        slp.leftMargin = theme.dp(6);
        addView(sendStopBtn, slp);

        wireInputListeners();
        applyTheme(theme);
    }

    void setEnterKeyMode(String pref) {
        String next = (pref == null || pref.isEmpty()) ? "send" : pref;
        boolean changed = !next.equals(this.enterKeyPref);
        this.enterKeyPref = next;
        applyEnterKeyMode(changed);
    }

    private void applyEnterKeyMode(boolean restartIme) {
        inputEdit.setRawInputType(rawInputTypeForEnterKey(enterKeyPref));
        inputEdit.setHorizontallyScrolling(false);
        inputEdit.setMaxLines(5);
        int keep = inputEdit.getImeOptions() & ~EditorInfo.IME_MASK_ACTION & ~EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        inputEdit.setImeOptions(keep | imeOptionsForEnterKey(enterKeyPref));
        if (restartIme && inputEdit.hasFocus()) {
            InputMethodManager imm = ctx.getSystemService(InputMethodManager.class);
            if (imm != null) imm.restartInput(inputEdit);
        }
    }

    View plusBtn() { return plusBtn; }
    EditText inputEdit() { return inputEdit; }
    void clearInputFocus() { inputEdit.clearFocus(); }
    String getInputText() { return inputEdit.getText().toString(); }

    void setInputText(String text, boolean moveSelectionToEnd, boolean focus) {
        suppressTextWatch = true;
        inputEdit.setText(text == null ? "" : text);
        if (moveSelectionToEnd) {
            inputEdit.setSelection(inputEdit.getText().length());
        }
        suppressTextWatch = false;
        if (focus) inputEdit.requestFocus();
    }

    void setInputTextAtCaret(String text, int caret) {
        String safe = text == null ? "" : text;
        suppressTextWatch = true;
        inputEdit.setText(safe);
        inputEdit.setSelection(Math.max(0, Math.min(safe.length(), caret)));
        suppressTextWatch = false;
    }

    boolean hasDraft(boolean hasAttachments) { return !getInputText().trim().isEmpty() || hasAttachments; }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == lastTheme) return;
        this.theme = nextTheme;
        this.lastTheme = nextTheme;

        SkinRules rules = theme.tokens.rules;
        SkinRules.ComposerPillStyle style = rules.composerPillStyle(theme.tokens, theme.dark);

        int borderInset = theme.borderPx(style.strokeDp());
        containerBg.configure(style.bgColor(), style.strokeColor(), style.strokeColor(),
            false, borderInset, theme.dpF(style.cornerDp()),
            0, 0f, 0f);
        int padV = theme.dp(style.containerPadVDp()) + borderInset;
        containerBg.applyPaddingTo(this, theme.dp(8) + borderInset, padV, theme.dp(6) + borderInset, padV);
        setMinimumHeight(theme.dp(style.minHeightDp()));
        ThemeDialogHelper.applyLowElevation(this, theme.dpF(style.elevationDp()), style.shadowColor());
        inputEdit.setMinWidth(theme.dp(48));

        if (plusBtn.getLayoutParams() instanceof LayoutParams plp) {
            plp.width = theme.dp(32);
            plp.height = theme.dp(32);
            int plusMarginV = theme.dp(style.plusBtnBottomDp());
            plp.topMargin = plusMarginV;
            plp.bottomMargin = plusMarginV;
            plp.rightMargin = theme.dp(6);
            plusBtn.setLayoutParams(plp);
        }
        if (interjectBtn.getLayoutParams() instanceof LayoutParams ilp) {
            ilp.bottomMargin = theme.dp(style.interjectBtnBottomDp());
            interjectBtn.setLayoutParams(ilp);
        }
        int inputPadV = theme.dp(style.inputPadVDp());
        inputEdit.setPadding(0, inputPadV, 0, inputPadV);
        inputEdit.setMinHeight(theme.dp(style.sendBtnSizeDp()));
        inputEdit.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);

        inputEdit.setHint(NativeTheme.t("输入 / 调用技能和命令"));
        inputEdit.setTextColor(theme.fg);
        inputEdit.setHintTextColor(theme.fgMuted);
        ComposerAttachMenuHelper.applyAccentCursor(inputEdit, theme);
        String fontTag = NativeFontLoader.activeFontTag();
        if (lastBodySp != theme.bodySp || lastFontScale != theme.fontScale
            || lastUseSerif != theme.useSerif || !fontTag.equals(lastFontTag)) {
            lastBodySp = theme.bodySp;
            lastFontScale = theme.fontScale;
            lastUseSerif = theme.useSerif;
            lastFontTag = fontTag;
            inputEdit.setTypeface(theme.uiTypeface);
            inputEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, (theme.bodySp + 0.5f) * NativeFontLoader.uiFontSizeAdjust());
            inputEdit.setLineSpacing(0f, 1.0f);
        }

        plusBtn.setContentDescription(NativeTheme.t("添加附件"));
        ThemeIcons.applyTo(plusBtn, "ic_plus", theme.fgSub);

        interjectBtn.setContentDescription(NativeTheme.t("插话"));
        interjectBg.setColor(theme.tokens.accentSoft);
        interjectBg.setCornerRadius(theme.dpF(17f));
        interjectBg.setStroke(0, 0);
        ThemeIcons.applyTo(interjectBtn, "ic_bolt_solid", theme.accent);

        lastBtnTheme = null;
        syncSendButtons(lastBusy, lastHasDraft);
    }

    void syncSendButtons(boolean busy, boolean hasDraft) {
        if (btnStyleInit && lastBtnTheme == theme && lastBusy == busy && lastHasDraft == hasDraft) {
            return;
        }
        btnStyleInit = true;
        lastBtnTheme = theme;
        lastBusy = busy;
        lastHasDraft = hasDraft;

        boolean showInterject = busy && hasDraft;
        int nextInterjectVis = showInterject ? VISIBLE : GONE;
        if (interjectBtn.getVisibility() != nextInterjectVis) {
            interjectBtn.setVisibility(nextInterjectVis);
        }

        boolean showStop = busy && !hasDraft;
        SkinRules rules = theme.tokens.rules;
        SkinRules.ComposerPillStyle style = rules.composerPillStyle(theme.tokens, theme.dark);

        int btnFill = theme.tokens.accentBtn;
        int btnSizeDp = style.sendBtnSizeDp();
        float btnRadiusPx = theme.dpF(btnSizeDp * 0.5f);
        sendStopBg.configure(btnFill, 0, 0, false, 0f, btnRadiusPx, 0, 0f, 0f);
        int btnPad = Math.round(theme.dpF(btnSizeDp == 34 ? 7.5f : style.sendIconPadDp()));
        sendStopBg.applyPaddingTo(sendStopBtn, btnPad, btnPad, btnPad, btnPad);
        if (sendStopBtn.getLayoutParams() instanceof LayoutParams slp) {
            int w = theme.dp(btnSizeDp) + sendStopBg.shadowInsetRightPx();
            int h = theme.dp(btnSizeDp) + sendStopBg.shadowInsetBottomPx();
            if (slp.width != w || slp.height != h) {
                slp.width = w;
                slp.height = h;
                sendStopBtn.setLayoutParams(slp);
            }
        }

        String iconName = showStop ? "ic_stop_solid" : "ic_send";
        int iconTint = theme.tokens.onAccent;
        ThemeIcons.applyTo(sendStopBtn, iconName, iconTint);
        sendStopBtn.setContentDescription(NativeTheme.t(showStop ? "停止" : "发送"));
    }

    private void wireInputListeners() {
        inputEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressTextWatch) return;
                if (listener != null) listener.onUserTextEdited(s == null ? "" : s.toString());
            }
        });

        inputEdit.setOnEditorActionListener((v, actionId, event) -> {
            boolean down = event == null || event.getAction() == KeyEvent.ACTION_DOWN;
            boolean ctrl = event != null && (event.isCtrlPressed() || event.isMetaPressed());
            boolean shift = event != null && event.isShiftPressed();
            if (actionId == EditorInfo.IME_NULL) {
                Editable ed = inputEdit.getText();
                if (event == null || ed == null || BaseInputConnection.getComposingSpanStart(ed) >= 0) return false;
            }
            if (shouldSendOnEditorAction(enterKeyPref, actionId, down, ctrl, shift)) {
                if (listener != null) listener.onCtrlEnterPressed();
                return true;
            }
            return false;
        });

        inputEdit.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                Editable ed = inputEdit.getText();
                if (ed != null && BaseInputConnection.getComposingSpanStart(ed) < 0
                        && shouldSendOnEnterKey(enterKeyPref, event.isCtrlPressed() || event.isMetaPressed(), event.isShiftPressed())) {
                    if (listener != null) listener.onCtrlEnterPressed();
                    return true;
                }
            }
            return false;
        });

        ViewCompat.setOnReceiveContentListener(inputEdit, RECEIVE_CONTENT_MIME_TYPES, (v, payload) -> {
            Pair<ContentInfoCompat, ContentInfoCompat> split = payload.partition(item -> item.getUri() != null);
            if (split.first != null && split.first.getClip() != null) {
                List<Uri> uris = extractClipUris(split.first.getClip());
                if (!uris.isEmpty() && listener != null) listener.onReceiveContentUris(uris);
            }
            return split.second;
        });

        OnDragListener dropListener = (v, event) -> handleDragEvent(v, event);
        setOnDragListener(dropListener);
        inputEdit.setOnDragListener(dropListener);
    }

    private boolean handleDragEvent(View target, DragEvent event) {
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                return event.getClipDescription() != null;
            case DragEvent.ACTION_DRAG_ENTERED:
                containerBg.setFocused(true);
                return true;
            case DragEvent.ACTION_DRAG_EXITED:
            case DragEvent.ACTION_DRAG_ENDED:
                containerBg.setFocused(false);
                return true;
            case DragEvent.ACTION_DROP:
                containerBg.setFocused(false);
                ClipData clip = event.getClipData();
                if (clip == null) return false;
                if (ctx instanceof Activity a) {
                    try { a.requestDragAndDropPermissions(event); }
                    catch (RuntimeException ignored) { /* 跨应用拖拽权限不可用时仍尝试直接读取 */ }
                }
                List<Uri> uris = extractClipUris(clip);
                if (!uris.isEmpty()) {
                    if (listener != null) listener.onReceiveContentUris(uris);
                    return true;
                }
                if (target != inputEdit) {
                    String droppedText = extractClipText(clip);
                    if (!droppedText.isEmpty()) {
                        insertDroppedText(droppedText);
                        return true;
                    }
                }
                return false;
            default:
                return false;
        }
    }

    private static List<Uri> extractClipUris(ClipData clip) {
        List<Uri> uris = new ArrayList<>();
        for (int i = 0, n = clip.getItemCount(); i < n; i++) {
            Uri u = clip.getItemAt(i).getUri();
            if (u != null) uris.add(u);
        }
        return uris;
    }

    private String extractClipText(ClipData clip) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0, n = clip.getItemCount(); i < n; i++) {
            CharSequence t = clip.getItemAt(i).coerceToText(ctx);
            if (t != null && t.length() > 0) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
            }
        }
        return sb.toString();
    }

    private void insertDroppedText(String text) {
        Editable ed = inputEdit.getText();
        if (ed == null) return;
        int start = Math.max(0, inputEdit.getSelectionStart());
        int end = Math.max(0, inputEdit.getSelectionEnd());
        if (start > end) { int tmp = start; start = end; end = tmp; }
        ed.replace(start, end, text);
    }

    private ImageView makeIconBtn(String desc, int sizeDp, int padDp) {
        ImageView iv = new ImageView(ctx);
        int sz = theme.dp(sizeDp);
        int pad = theme.dp(padDp);
        iv.setLayoutParams(new LayoutParams(sz, sz));
        iv.setPadding(pad, pad, pad, pad);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        return iv;
    }
}

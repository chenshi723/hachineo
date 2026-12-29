package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ToolStepPreview;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 步骤卡片富内容渲染辅助类（对齐 Web 02b-tool-render.js，纯解析统一委托 ui/model/ToolStepPreview）：
 * - update_steps / TodoWrite：渲染紧凑勾选清单（.tsteps / .tstep），消除原始 steps JSON；
 * - edit_file / write_file：渲染红绿行级改动对比（.tdiff）+ 剩余参数。
 */
public final class ToolStepRichBodyHelper {
    private ToolStepRichBodyHelper() {}

    public record RichBindResult(boolean hasSteps, String remainingInput) {}

    /** 在 RowViews 内绑定 update_steps 清单或 edit_file 红绿 diff（单次 JSON 解析），返回剩余未消费的 inputJson。 */
    public static RichBindResult bindRichSection(
        ToolStepViewHelper.RowViews rv,
        String toolName,
        String rawInput,
        NativeTheme theme,
        boolean themeChanged
    ) {
        if (rawInput == null || rawInput.isEmpty()) {
            clearRichSection(rv);
            return new RichBindResult(false, "");
        }
        String rawKey = (toolName == null ? "" : toolName) + "\u0000" + rawInput;
        if (!themeChanged && rv.richVisible && rawKey.equals(rv.lastRichKey)) {
            if (rv.richBox.getVisibility() != View.VISIBLE) rv.richBox.setVisibility(View.VISIBLE);
            return new RichBindResult(rv.lastRichHasSteps, rv.lastRichRestJson);
        }
        ToolStepPreview.Decoded decoded = ToolStepPreview.decode(toolName, rawInput);
        if (decoded.hasSteps()) {
            if (themeChanged || !rawKey.equals(rv.lastRichKey) || !rv.richVisible) {
                rv.lastRichKey = rawKey;
                rv.lastRichHasSteps = true;
                rv.lastRichRestJson = decoded.remainingInput();
                renderStepsChecklist(rv.richBox, decoded.steps(), theme);
            }
            rv.richVisible = true;
            if (rv.richBox.getVisibility() != View.VISIBLE) rv.richBox.setVisibility(View.VISIBLE);
            return new RichBindResult(true, decoded.remainingInput());
        }
        if (decoded.hasDiff()) {
            if (themeChanged || !rawKey.equals(rv.lastRichKey) || !rv.richVisible) {
                rv.lastRichKey = rawKey;
                rv.lastRichHasSteps = false;
                rv.lastRichRestJson = decoded.remainingInput();
                renderEditDiff(rv.richBox, decoded.diff(), theme);
            }
            rv.richVisible = true;
            if (rv.richBox.getVisibility() != View.VISIBLE) rv.richBox.setVisibility(View.VISIBLE);
            return new RichBindResult(false, decoded.remainingInput());
        }
        clearRichSection(rv);
        return new RichBindResult(false, decoded.remainingInput());
    }

    public static void clearRichSection(ToolStepViewHelper.RowViews rv) {
        if (rv == null || rv.richBox == null) {
            if (rv != null) {
                rv.richVisible = false;
                rv.lastRichKey = "";
                rv.lastRichHasSteps = false;
                rv.lastRichRestJson = "";
            }
            return;
        }
        if (rv.richVisible) {
            rv.richVisible = false;
            rv.richBox.setVisibility(View.GONE);
        }
        if (rv.richDivider != null && rv.richDivider.getVisibility() != View.GONE) rv.richDivider.setVisibility(View.GONE);
        if (!rv.lastRichKey.isEmpty()) {
            rv.lastRichKey = "";
            rv.lastRichHasSteps = false;
            rv.lastRichRestJson = "";
            rv.richBox.removeAllViews();
        }
    }

    /** 在 host 内渲染 Web .tsteps / .tstep 清单行。 */
    public static void renderStepsChecklist(LinearLayout host, ToolStepPreview.ParsedSteps ps, NativeTheme theme) {
        if (host == null || ps == null || theme == null) return;
        Context ctx = host.getContext();
        host.removeAllViews();
        int rowGap = theme.dp(2);
        for (int i = 0; i < ps.items().size(); i++) {
            ToolStepPreview.StepItem it = ps.items().get(i);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            row.setPadding(0, theme.dp(2), 0, theme.dp(2));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = rowGap;
            host.addView(row, rlp);

            FrameLayout icSlot = new FrameLayout(ctx);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(12), theme.dp(19));
            ilp.setMarginEnd(theme.dp(8));
            row.addView(icSlot, ilp);

            if ("in_progress".equals(it.status()) || "pending".equals(it.status())) {
                View dot = new View(ctx);
                GradientDrawable gd = new GradientDrawable();
                gd.setShape(GradientDrawable.OVAL);
                if ("in_progress".equals(it.status())) {
                    gd.setColor(theme.accent);
                } else {
                    gd.setColor(0x00000000);
                    gd.setStroke(theme.borderPx(1.3f), ThemeTokens.withAlpha(theme.tokens.fg3Decor, 166));
                }
                dot.setBackground(gd);
                FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(theme.dp(6), theme.dp(6), Gravity.CENTER);
                icSlot.addView(dot, dlp);
            } else {
                TextView ic = new TextView(ctx);
                String glyph = "done".equals(it.status()) ? "✓" : ("failed".equals(it.status()) ? "✗" : "–");
                int icColor = "done".equals(it.status()) ? theme.okColor
                    : ("failed".equals(it.status()) ? theme.errColor : theme.tokens.fg3Decor);
                ic.setText(glyph);
                ic.setTextColor(icColor);
                ic.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
                ic.setTypeface(theme.uiBoldTypeface);
                ic.setIncludeFontPadding(false);
                ic.setGravity(Gravity.CENTER);
                icSlot.addView(ic, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
            }

            TextView titleTv = new TextView(ctx);
            titleTv.setText(it.title());
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            titleTv.setIncludeFontPadding(false);
            titleTv.setLineSpacing(0f, 1.35f);
            if ("in_progress".equals(it.status())) {
                titleTv.setTextColor(theme.fg);
                titleTv.setTypeface(theme.uiBoldTypeface);
            } else if ("failed".equals(it.status())) {
                titleTv.setTextColor(theme.errColor);
                titleTv.setTypeface(theme.uiTypeface);
            } else if ("skipped".equals(it.status())) {
                titleTv.setTextColor(theme.tokens.fg3Decor);
                titleTv.setTypeface(theme.uiTypeface);
                titleTv.setPaintFlags(titleTv.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            } else {
                titleTv.setTextColor(theme.fgSub);
                titleTv.setTypeface(theme.uiTypeface);
            }
            row.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if ("failed".equals(it.status())) {
                TextView tag = new TextView(ctx);
                tag.setText(UiCopy.failed());
                tag.setTextColor(theme.errColor);
                tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
                tag.setTypeface(theme.uiTypeface);
                tag.setIncludeFontPadding(false);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tlp.setMarginStart(theme.dp(6));
                row.addView(tag, tlp);
            }
        }
    }

    /** 在 host 内渲染 Web .tdiff 红绿行级改动对比。 */
    public static void renderEditDiff(LinearLayout host, ToolStepPreview.ParsedDiff pd, NativeTheme theme) {
        if (host == null || pd == null || theme == null) return;
        Context ctx = host.getContext();
        host.removeAllViews();

        TextView lbl = new TextView(ctx);
        lbl.setText(NativeTheme.t("改动"));
        lbl.setTextColor(theme.fgMuted);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));
        lbl.setTypeface(theme.uiTypeface);
        lbl.setIncludeFontPadding(false);
        lbl.setPadding(0, 0, 0, theme.dp(4));
        host.addView(lbl);

        LinearLayout diffBox = new LinearLayout(ctx);
        diffBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(0x00000000);
        boxBg.setCornerRadius(theme.dpF(6f));
        diffBox.setBackground(boxBg);
        diffBox.setClipToOutline(true);
        host.addView(diffBox, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int delBg = ThemeTokens.withAlpha(theme.errColor, 26);
        int addBg = ThemeTokens.withAlpha(theme.okColor, 26);
        int padH = theme.dp(6);
        float diffR = theme.dpF(6f);
        int lineCount = pd.lines().size();
        for (int i = 0; i < lineCount; i++) {
            ToolStepPreview.DiffLine dl = pd.lines().get(i);
            TextView tv = new TextView(ctx);
            tv.setTypeface(theme.monoTypeface);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.6f));
            tv.setIncludeFontPadding(false);
            tv.setLineSpacing(0f, 1.35f);
            tv.setPadding(padH, theme.dp(1), padH, theme.dp(1));
            int rowBg = 0;
            if ("del".equals(dl.kind())) {
                tv.setText("- " + dl.text());
                tv.setTextColor(theme.errColor);
                rowBg = delBg;
            } else if ("add".equals(dl.kind())) {
                tv.setText("+ " + dl.text());
                tv.setTextColor(theme.okColor);
                rowBg = addBg;
            } else if ("gap".equals(dl.kind())) {
                tv.setText(dl.text());
                tv.setTextColor(theme.tokens.fg3Decor);
            } else {
                tv.setText("  " + dl.text());
                tv.setTextColor(theme.tokens.fg3Decor);
            }
            if (rowBg != 0) {
                float topR = (i == 0) ? diffR : 0f;
                float botR = (i == lineCount - 1) ? diffR : 0f;
                if (topR > 0f || botR > 0f) {
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(rowBg);
                    bg.setCornerRadii(new float[] { topR, topR, topR, topR, botR, botR, botR, botR });
                    tv.setBackground(bg);
                } else {
                    tv.setBackgroundColor(rowBg);
                }
            }
            diffBox.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private static final Pattern SHELL_OUT_SEP = Pattern.compile("\\r?\\n(?:Command|Log) output:\\r?\\n");
    private static final Pattern SHELL_EXIT_RE = Pattern.compile(
        "^Command (?:exited with code (\\d+)|was terminated by signal (\\S+?))\\.?$",
        Pattern.MULTILINE
    );

    /** 纯 JVM 命令行非 0 退出码解析（精确对齐 Web 02b-tool-render.js shellExitNote）。 */
    public static String shellExitNote(String name, String inputPreview, String outputPreview) {
        if (outputPreview == null || outputPreview.isEmpty() || !isShellTool(name, inputPreview)) return "";
        String hdr;
        Matcher sep = SHELL_OUT_SEP.matcher(outputPreview);
        if (sep.find()) {
            hdr = outputPreview.substring(0, sep.start());
        } else {
            int end = outputPreview.length();
            int nl = 0;
            for (int i = 0; i < end; i++) {
                if (outputPreview.charAt(i) == '\n' && ++nl >= 6) {
                    end = i;
                    break;
                }
            }
            hdr = outputPreview.substring(0, end);
        }
        if (hdr.length() > 800) hdr = hdr.substring(0, 800);
        Matcher m = SHELL_EXIT_RE.matcher(hdr);
        if (!m.find()) return "";
        String code = m.group(1);
        if (code != null) {
            return "0".equals(code) ? "" : NativeTheme.f("退出码 {0}", code);
        }
        String sig = m.group(2);
        return (sig == null || sig.isEmpty()) ? "" : NativeTheme.f("被 {0} 终止", sig);
    }

    private static boolean isShellTool(String name, String inputPreview) {
        String bn = ToolStepPreview.baseToolKey(name);
        if ("bash".equals(bn) || "powershell".equals(bn) || "run_command".equals(bn)
            || "run_shell".equals(bn) || "execute_command".equals(bn) || "shell".equals(bn)
            || "terminal".equals(bn)) {
            return true;
        }
        return inputPreview != null
            && (inputPreview.contains("\"CommandLine\"") || inputPreview.contains("\"command\""));
    }
}

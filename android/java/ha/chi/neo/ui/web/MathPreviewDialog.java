package ha.chi.neo.ui.web;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MathBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.UiColorTokens;
import ha.chi.neo.ui.theme.UiCopy;

import java.io.ByteArrayInputStream;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 复杂矩阵 / 多重积分公式按需离线 KaTeX 预览窗（用完即毁，0 网关 Cookie，不挂载 CCApp）。
 * 静态资源严格经 shouldInterceptRequest -> NativeHostBridge.fetchStatic() 验 X-CC-Mac，屏蔽所有外网。
 */
public final class MathPreviewDialog {
    private static final String VIRTUAL_ORIGIN = "https://katex.local";
    private static final SecureRandom NONCE_RNG = new SecureRandom();

    private MathPreviewDialog() {}

    private static Activity findHostActivity(Context ctx) {
        Context cur = ctx;
        for (int i = 0; cur != null && i < 8; i++) {
            if (cur instanceof Activity a) return a;
            if (!(cur instanceof ContextWrapper cw)) break;
            cur = cw.getBaseContext();
        }
        return null;
    }

    public static Dialog show(Context ctx, MathBlock block, NativeTheme theme, Runnable onCopyTex) {
        if (ctx == null || block == null) return null;
        Activity hostAct = findHostActivity(ctx);
        if (hostAct != null && (hostAct.isFinishing() || hostAct.isDestroyed())) return null;
        Dialog dialog = ThemeDialogHelper.createDialog(ctx, ThemeDialogHelper.resolveNoAnimDialogTheme(ctx, theme.dark));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.tokens.bg2);
        bg.setCornerRadius(theme.dpF(theme.tokens.cornerCardDp));
        int strokePx = theme.tokens.borderCardDp > 0f
            ? Math.max(1, Math.round(theme.dpF(theme.tokens.borderCardDp))) : 0;
        bg.setStroke(strokePx, theme.tokens.borderSubtle);
        sheet.setBackground(bg);

        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(theme.dp(16), theme.dp(12), theme.dp(14), theme.dp(10));
        sheet.addView(bar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(ctx);
        title.setText(NativeTheme.t("公式预览（离线 KaTeX）"));
        title.setTextColor(theme.fg);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        title.setTypeface(theme.uiBoldTypeface);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView copyBtn = makeBtn(ctx, NativeTheme.t("复制 TeX"), theme.accent, theme);
        copyBtn.setOnClickListener(v -> {
            if (onCopyTex != null) onCopyTex.run();
        });
        bar.addView(copyBtn);

        TextView closeBtn = makeBtn(ctx, UiCopy.close(), theme.fgSub, theme);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = theme.dp(8);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        bar.addView(closeBtn, clp);

        ToolWebPane.ensureWebViewHardened();
        WebView createdWeb = null;
        try {
            createdWeb = new WebView(ctx);
        } catch (Throwable ignored) { /* WebView 不可用或正在更新时退回纯文本 TeX 展示 */ }

        final WebView[] webRef = { createdWeb };
        if (createdWeb != null) {
            final WebView web = createdWeb;
            web.setBackgroundColor(theme.surface);
            WebSettings ws = web.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(false);
            ws.setDatabaseEnabled(false);
            ws.setAllowFileAccess(false);
            ws.setAllowContentAccess(false);
            ws.setAllowFileAccessFromFileURLs(false);
            ws.setAllowUniversalAccessFromFileURLs(false);
            // 需放行 https://katex.local 走 shouldInterceptRequest，严格靠下方 CSP + 白名单阻断全部外网
            ws.setBlockNetworkLoads(false);
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            ws.setJavaScriptCanOpenWindowsAutomatically(false);
            ws.setSupportMultipleWindows(false);
            ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

            web.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return true; // 禁止一切跳转
                }

                @Override
                public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    if (request == null || !"GET".equals(request.getMethod())) return emptyBlocked();
                    Uri u = request.getUrl();
                    if (u == null || !"https".equals(u.getScheme())
                        || !"katex.local".equals(u.getEncodedAuthority())
                        || u.getEncodedQuery() != null || u.getFragment() != null) {
                        return emptyBlocked();
                    }
                    String path = u.getEncodedPath();
                    if (!isAllowedKatexAssetPath(path)) return emptyBlocked();
                    WebResourceResponse r = NativeHostBridge.fetchStatic(path);
                    return r != null ? r : emptyBlocked();
                }

                @Override
                public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                    webRef[0] = null;
                    destroyWebViewQuietly(view);
                    if (sheet.getChildCount() <= 1) {
                        sheet.addView(buildPlainFallbackView(ctx, block.tex(), theme), new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, theme.dp(240)));
                    }
                    return true;
                }
            });

            sheet.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, theme.dp(240)));

            String html = buildHtml(block.tex(), theme);
            web.loadDataWithBaseURL(VIRTUAL_ORIGIN + "/", html, "text/html", "UTF-8", null);
        } else {
            sheet.addView(buildPlainFallbackView(ctx, block.tex(), theme), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, theme.dp(240)));
        }

        dialog.setOnDismissListener(d -> {
            WebView w = webRef[0];
            webRef[0] = null;
            destroyWebViewQuietly(w);
        });

        dialog.setContentView(sheet);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int w = Math.min(ctx.getResources().getDisplayMetrics().widthPixels - theme.dp(32), theme.dp(640));
            win.setLayout(w, WindowManager.LayoutParams.WRAP_CONTENT);
            win.setGravity(Gravity.CENTER);
        }
        ThemeDialogHelper.showZeroAnim(dialog);
        if (!dialog.isShowing()) {
            WebView w = webRef[0];
            webRef[0] = null;
            destroyWebViewQuietly(w);
            return null;
        }
        return dialog;
    }

    private static void destroyWebViewQuietly(WebView web) {
        if (web == null) return;
        // 先脱离父容器、再停载并无条件销毁 WebView，避免前步抛错跳过 destroy()（B5-18）
        try {
            if (web.getParent() instanceof ViewGroup p) p.removeView(web);
        } catch (Throwable ignored) { /* 脱离父容器 */ }
        try {
            web.stopLoading();
        } catch (Throwable ignored) { /* 停止加载 */ }
        try {
            web.destroy();
        } catch (Throwable ignored) { /* 弹窗销毁清理 WebView */ }
    }

    private static ScrollView buildPlainFallbackView(Context ctx, String tex, NativeTheme theme) {
        ScrollView sv = new ScrollView(ctx);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setBackgroundColor(theme.surface);
        TextView tv = new TextView(ctx);
        tv.setText(tex == null ? "" : tex);
        tv.setTextColor(theme.fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));
        tv.setTypeface(theme.monoTypeface);
        tv.setPadding(theme.dp(16), theme.dp(14), theme.dp(16), theme.dp(14));
        sv.addView(tv, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private static TextView makeBtn(Context ctx, String text, int fg, NativeTheme theme) {
        TextView b = new TextView(ctx);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        b.setTypeface(theme.uiBoldTypeface);
        b.setStateListAnimator(null);
        b.setPadding(theme.dp(10), theme.dp(5), theme.dp(10), theme.dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.tokens.bg3);
        bg.setCornerRadius(theme.dpF(Math.min(8f, theme.tokens.cornerChipDp)));
        b.setBackground(bg);
        return b;
    }

    /** 严格校验离线 KaTeX 资源白名单（仅允许固定 CSS/JS 与字体文件，拒绝遍历/编码绕过，B5-18）。 */
    public static boolean isAllowedKatexAssetPath(String encodedPath) {
        if (encodedPath == null || encodedPath.isEmpty()) return false;
        if ("/vendor/katex/katex.min.css".equals(encodedPath)
            || "/vendor/katex/katex.min.js".equals(encodedPath)) {
            return true;
        }
        String prefix = "/vendor/katex/fonts/";
        if (!encodedPath.startsWith(prefix)) return false;
        String file = encodedPath.substring(prefix.length());
        if (file.isEmpty() || file.contains("/") || file.contains("..") || file.contains("%")) return false;
        return file.matches("[A-Za-z0-9._-]+\\.(?:woff2?|ttf)");
    }

    private static WebResourceResponse emptyBlocked() {
        return new WebResourceResponse(
            "text/plain", "UTF-8", 403, "Forbidden", null,
            new ByteArrayInputStream(new byte[0])
        );
    }

    public static String buildHtml(String tex, NativeTheme theme) {
        int bg = theme != null ? theme.surface : UiColorTokens.FALLBACK_DARK_SURFACE;
        int fg = theme != null ? theme.fg : UiColorTokens.FALLBACK_LIGHT_TEXT;
        String bgHex = String.format("#%06X", 0xFFFFFF & bg);
        String fgHex = String.format("#%06X", 0xFFFFFF & fg);
        String escaped = escapeJsString(tex == null ? "" : tex);
        byte[] rawNonce = new byte[16];
        NONCE_RNG.nextBytes(rawNonce);
        String nonce = Base64.getEncoder().encodeToString(rawNonce);
        return "<!doctype html><html><head><meta charset='utf-8'>"
            + "<meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; "
            + "style-src https://katex.local 'unsafe-inline'; script-src https://katex.local 'nonce-" + nonce + "'; "
            + "font-src https://katex.local; connect-src 'none'; img-src 'none'; frame-src 'none'; "
            + "object-src 'none'; base-uri 'none'; form-action 'none';\">"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<link rel='stylesheet' href='/vendor/katex/katex.min.css'>"
            + "<style>body{margin:0;padding:18px;background:" + bgHex + ";color:" + fgHex
            + ";font-size:18px;overflow:auto;display:flex;align-items:center;justify-content:center;min-height:180px;box-sizing:border-box}"
            + "pre{white-space:pre-wrap;font-size:14px;}</style></head><body>"
            + "<div id='out'></div>"
            + "<script src='/vendor/katex/katex.min.js'></script>"
            + "<script nonce='" + nonce + "'>(function(){var s=" + escaped + ";var el=document.getElementById('out');"
            + "if(window.katex){try{el.innerHTML=katex.renderToString(s,{displayMode:true,throwOnError:false});return;}catch(e){/* katex fallback */}}"
            + "var p=document.createElement('pre');p.textContent=s;el.appendChild(p);})();</script>"
            + "</body></html>";
    }

    private static String escapeJsString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '<' -> sb.append("\\u003C");
                case '>' -> sb.append("\\u003E");
                case '\u2028' -> sb.append("\\u2028");
                case '\u2029' -> sb.append("\\u2029");
                default -> sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }
}

package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsDeviceModels.PrivAuditEntry;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** 设备与权限页辅助：PageConsent 停留票据拼装与 Shizuku 特权审计列表适配器。 */
final class DeviceShizukuAux {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private DeviceShizukuAux() {}

    static void setPageVisible(Context ctx, boolean visible) {
        NativeHostBridge.setDeviceSettingsVisible(ctx, visible);
    }

    static Map<String, Object> withPageTicket(Context ctx, Map<String, Object> base, String op, String arg) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        String ticket = NativeHostBridge.deviceConsentTicket(ctx, op, arg);
        if (ticket != null && !ticket.isEmpty()) out.put("pageTicket", ticket);
        return out;
    }

    static Map<String, Object> withDevSetTicket(Context ctx, Map<String, Object> patch, boolean isMasterOn, boolean isA11yChange) {
        if (!isMasterOn && !isA11yChange) return patch;
        boolean askOn = isMasterOn && Boolean.TRUE.equals(patch.get("on"));
        String mode = isA11yChange && patch.get("a11y") instanceof String s ? s : "";
        boolean askMode = "auto".equals(mode) || "on".equals(mode);
        if (!askOn && !askMode) return patch;
        String arg = (askOn ? "1" : "0") + ":" + (askMode ? mode : "");
        return withPageTicket(ctx, patch, "dev_set", arg);
    }

    static boolean isTransientErr(String msg) {
        if (msg == null || msg.isEmpty()) return false;
        String lo = msg.toLowerCase(Locale.ROOT);
        return lo.contains("http 502") || lo.contains("http 503") || lo.contains("http 504") || lo.contains("failed to fetch")
            || lo.contains("networkerror") || lo.contains("load failed") || lo.contains("connection refused") || lo.contains("timed out");
    }

    static void attachNestedScrollGuard(RecyclerView rv) {
        rv.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            private float lx, ly;
            @Override public boolean onInterceptTouchEvent(@NonNull RecyclerView v, @NonNull MotionEvent e) {
                ViewParent p = v.getParent();
                if (p == null) return false;
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    lx = e.getX();
                    ly = e.getY();
                    if (v.canScrollVertically(-1) || v.canScrollVertically(1)) p.requestDisallowInterceptTouchEvent(true);
                } else if (a == MotionEvent.ACTION_MOVE) {
                    float dx = e.getX() - lx, dy = e.getY() - ly;
                    lx = e.getX();
                    ly = e.getY();
                    if (Math.abs(dy) >= Math.abs(dx)) {
                        boolean can = dy < 0f ? v.canScrollVertically(1)
                            : (dy > 0f ? v.canScrollVertically(-1) : (v.canScrollVertically(-1) || v.canScrollVertically(1)));
                        p.requestDisallowInterceptTouchEvent(can);
                    }
                } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    p.requestDisallowInterceptTouchEvent(false);
                }
                return false;
            }
        });
    }

    static final class AuditPanel extends LinearLayout {
        private final Context appCtx;
        private final DeviceShizukuCard.Callbacks cb;
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final GradientDrawable bg = new GradientDrawable();
        private final TextView summaryTv, refreshBtn, closeBtn;
        private final RecyclerView list;
        private final AuditAdapter adapter;
        private final AtomicInteger seq = new AtomicInteger(0);
        private NativeTheme theme;
        private List<PrivAuditEntry> items = List.of();
        private String err = "";
        private boolean expanded, loading, loaded;
        private volatile boolean destroyed;

        AuditPanel(Context ctx, NativeTheme theme, DeviceShizukuCard.Callbacks cb) {
            super(ctx);
            Context app = ctx.getApplicationContext();
            this.appCtx = app != null ? app : ctx;
            this.theme = theme;
            this.cb = cb;
            setOrientation(VERTICAL);
            setVisibility(GONE);
            setBackground(bg);
            LinearLayout head = DeviceShizukuCard.hRow(ctx);
            summaryTv = DeviceShizukuCard.makeTv(ctx, theme, 12f, false, theme.fgMuted);
            refreshBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, this::load);
            closeBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, () -> hide());
            head.addView(summaryTv, new LayoutParams(0, WC, 1f));
            head.addView(refreshBtn, DeviceShizukuCard.lp(WC, WC, theme.dp(6), 0, 0, 0));
            head.addView(closeBtn, DeviceShizukuCard.lp(WC, WC, theme.dp(6), 0, 0, 0));
            list = new RecyclerView(ctx) {
                @Override protected void onMeasure(int ws, int hs) {
                    super.onMeasure(ws, MeasureSpec.makeMeasureSpec(AuditPanel.this.theme.dp(300), MeasureSpec.AT_MOST));
                }
            };
            list.setLayoutManager(new LinearLayoutManager(ctx));
            list.setItemAnimator(null);
            list.setOverScrollMode(OVER_SCROLL_NEVER);
            list.setVisibility(GONE);
            adapter = new AuditAdapter(theme);
            list.setAdapter(adapter);
            attachNestedScrollGuard(list);
            addView(head, new LayoutParams(MP, WC));
            addView(list, DeviceShizukuCard.lp(MP, WC, 0, theme.dp(6), 0, 0));
            refreshTexts();
            applyTheme(theme);
        }

        void toggle() { expanded = !expanded; setVisibility(expanded ? VISIBLE : GONE); if (expanded) load(); }
        void hide() { expanded = false; setVisibility(GONE); }
        void destroy() { destroyed = true; mainHandler.removeCallbacksAndMessages(null); }

        void refreshTexts() {
            refreshBtn.setText(UiCopy.refresh());
            closeBtn.setText(NativeTheme.t("收起"));
            if (expanded) render();
        }

        void applyTheme(NativeTheme next) {
            if (next == null) return;
            theme = next;
            DeviceShizukuCard.styleSubBox(bg, next);
            setPadding(next.dp(10), next.dp(10), next.dp(10), next.dp(10));
            DeviceShizukuCard.styleTv(summaryTv, next, 12f, false, next.fgMuted);
            PageShellKit.StyledButton.styleButton(refreshBtn, next, "ghost", true);
            PageShellKit.StyledButton.styleButton(closeBtn, next, "ghost", true);
            adapter.refreshStyle(next);
            if (expanded) render();
        }

        private void load() {
            int visit = cb.activeVisit(), mySeq = seq.incrementAndGet();
            loading = true;
            err = "";
            render();
            cb.execStatusIo(() -> {
                SettingsCoreClient.PrivAuditResult r = SettingsCoreClient.fetchPrivAudit(appCtx);
                mainHandler.post(() -> {
                    if (destroyed || mySeq != seq.get() || !cb.isVisible(visit)) return;
                    loading = false;
                    loaded = true;
                    if (!r.ok() || r.data() == null) {
                        err = r.error().isEmpty() ? UiCopy.readFailed() : r.error();
                        items = List.of();
                    } else {
                        err = "";
                        items = r.data().items();
                    }
                    if (expanded) render();
                });
            });
        }

        private void render() {
            if (loading && !loaded) { summaryTv.setText(UiCopy.loading()); list.setVisibility(GONE); adapter.submitList(null); return; }
            if (!err.isEmpty()) { summaryTv.setText(err); list.setVisibility(GONE); adapter.submitList(null); return; }
            if (items.isEmpty()) { summaryTv.setText(NativeTheme.t("还没有经 priv 执行过命令")); list.setVisibility(GONE); adapter.submitList(null); return; }
            int count = Math.min(SettingsDeviceModels.MAX_AUDIT_ENTRIES, items.size());
            summaryTv.setText(NativeTheme.f("最近 {0} 条（最新的在前）。只记在本机，不上传。", count));
            list.setVisibility(VISIBLE);
            adapter.submitList(new ArrayList<>(count == items.size() ? items : items.subList(0, count)));
        }
    }

    static final class AuditAdapter extends RecyclerView.Adapter<AuditVH> {
        private static final DiffUtil.ItemCallback<PrivAuditEntry> DIFF = new DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull PrivAuditEntry a, @NonNull PrivAuditEntry b) {
                return a.timeMs() == b.timeMs() && a.by().equals(b.by()) && a.cmd().equals(b.cmd());
            }
            @Override public boolean areContentsTheSame(@NonNull PrivAuditEntry a, @NonNull PrivAuditEntry b) {
                return a.equals(b);
            }
        };
        private final AsyncListDiffer<PrivAuditEntry> differ = new AsyncListDiffer<>(this, DIFF);
        private NativeTheme theme;
        private SimpleDateFormat fmt;
        private Locale fmtLoc;

        AuditAdapter(NativeTheme t) { this.theme = t; }
        void submitList(List<PrivAuditEntry> items) { differ.submitList(items == null || items.isEmpty() ? null : items); }
        void refreshStyle(NativeTheme t) {
            if (t != null) theme = t;
            fmt = null;
            int n = getItemCount();
            if (n > 0) notifyItemRangeChanged(0, n);
        }
        @Override public int getItemCount() { return differ.getCurrentList().size(); }
        @NonNull @Override public AuditVH onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            return new AuditVH(parent.getContext(), theme);
        }
        @Override public void onBindViewHolder(@NonNull AuditVH h, int pos) {
            Locale loc = DeviceShizukuCard.appLocale();
            if (fmt == null || !loc.equals(fmtLoc)) {
                fmtLoc = loc;
                fmt = new SimpleDateFormat("MM-dd HH:mm:ss", loc);
            }
            h.bind(differ.getCurrentList().get(pos), pos, theme, fmt, loc);
        }
    }

    static final class AuditVH extends RecyclerView.ViewHolder {
        private final View divider;
        private final TextView metaTv, cmdTv;
        private final PageShellKit.StatusPill rcPill;

        AuditVH(Context ctx, NativeTheme t) {
            super(DeviceShizukuCard.vBox(ctx));
            LinearLayout root = (LinearLayout) itemView;
            root.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            divider = DeviceShizukuCard.makeDivider(ctx, t);
            root.addView(divider, DeviceShizukuCard.lp(MP, t.borderPx(1f), 0, t.dp(6), 0, t.dp(6)));
            LinearLayout meta = DeviceShizukuCard.hRow(ctx);
            metaTv = DeviceShizukuCard.makeTv(ctx, t, 11.5f, false, t.fgMuted);
            rcPill = new PageShellKit.StatusPill(ctx, t, "ok", "", false);
            meta.addView(metaTv, new LinearLayout.LayoutParams(0, WC, 1f));
            meta.addView(rcPill, DeviceShizukuCard.lp(WC, WC, t.dp(6), 0, 0, 0));
            cmdTv = DeviceShizukuCard.makeTv(ctx, t, 12f, false, t.fg);
            cmdTv.setTypeface(t.monoTypeface);
            root.addView(meta, new LinearLayout.LayoutParams(MP, WC));
            root.addView(cmdTv, DeviceShizukuCard.lp(MP, WC, 0, t.dp(2), 0, 0));
        }

        void bind(PrivAuditEntry e, int pos, NativeTheme t, SimpleDateFormat fmt, Locale loc) {
            divider.setVisibility(pos > 0 ? View.VISIBLE : View.GONE);
            divider.setBackgroundColor(t.divider);
            ViewGroup.LayoutParams dp = divider.getLayoutParams();
            if (dp != null) dp.height = t.borderPx(1f);
            DeviceShizukuCard.styleTv(metaTv, t, 11.5f, false, t.fgMuted);
            metaTv.setText((e.timeMs() > 0L ? fmt.format(new Date(e.timeMs())) : "--")
                + " · " + NativeTheme.t(e.callerLabelZh())
                + (e.durationMs() >= 1000L ? String.format(loc, " · %.1fs", e.durationMs() / 1000.0) : ""));
            rcPill.applyTheme(t);
            rcPill.setStatus(e.rc() == 0 ? "ok" : "err", "rc=" + e.rc());
            cmdTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12f));
            cmdTv.setTypeface(t.monoTypeface);
            cmdTv.setTextColor(e.rc() == 0 ? t.fg : t.errColor);
            cmdTv.setText(e.cmd());
        }
    }
}

package ha.chi.neo.ui.chat.core;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ParagraphTextView;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * 鼠标 / 触控板 / 手写笔跨块拖选控制器（由 RecyclerView.OnItemTouchListener 驱动，严禁在列表调 setTextIsSelectable）。
 */
public final class ChatSelectionOverlay implements RecyclerView.OnItemTouchListener {
    private final RecyclerView recyclerView;
    private final ChatAdapter adapter;
    private final BiConsumer<String, String> onCopy;
    private final int touchSlop;
    private NativeTheme theme;

    // 鼠/笔跨块选字状态
    private boolean draggingPointer;
    private float downX;
    private float downY;
    private int startPos = -1;
    private int startOff = -1;
    private int endPos = -1;
    private int endOff = -1;
    private String selectedTextCache = "";
    private Runnable onSelectionStateChanged;
    private final int[] rvLoc = new int[2];
    private final int[] tvLoc = new int[2];

    public ChatSelectionOverlay(
        RecyclerView recyclerView,
        ChatAdapter adapter,
        NativeTheme theme,
        BiConsumer<String, String> onCopy
    ) {
        this.recyclerView = recyclerView;
        this.adapter = adapter;
        this.theme = theme;
        this.onCopy = onCopy;
        this.touchSlop = ViewConfiguration.get(recyclerView.getContext()).getScaledTouchSlop();
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    public void setOnSelectionStateChanged(Runnable cb) {
        this.onSelectionStateChanged = cb;
    }

    public boolean hasPointerSelection() {
        return !selectedTextCache.isEmpty();
    }

    public void copyPointerSelection() {
        if (!selectedTextCache.isEmpty() && onCopy != null) {
            onCopy.accept(selectedTextCache, NativeTheme.t("已选文字"));
        }
        clearPointerSelection();
    }

    public String consumePointerSelection() {
        String s = selectedTextCache;
        clearPointerSelection();
        return s;
    }

    public void clearPointerSelection() {
        draggingPointer = false;
        startPos = -1;
        startOff = -1;
        endPos = -1;
        endOff = -1;
        selectedTextCache = "";
        adapter.setSelectionRanges(Collections.emptyMap());
        if (onSelectionStateChanged != null) onSelectionStateChanged.run();
    }

    // ── 鼠标 / 触控板 / 手写笔跨块拖选 ──────────────────────────────────
    @Override
    public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
        int toolType = e.getToolType(0);
        boolean isPointer = toolType == MotionEvent.TOOL_TYPE_MOUSE || toolType == MotionEvent.TOOL_TYPE_STYLUS;
        if (!isPointer) return false;

        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            downX = e.getX();
            downY = e.getY();
            Hit hit = hitTest(e.getX(), e.getY());
            if (hit != null) {
                draggingPointer = true;
                startPos = hit.pos;
                startOff = hit.offset;
                endPos = hit.pos;
                endOff = hit.offset;
                return false;
            }
            if (hasPointerSelection()) clearPointerSelection();
        } else if (act == MotionEvent.ACTION_MOVE && draggingPointer) {
            if (Math.hypot(e.getX() - downX, e.getY() - downY) <= touchSlop) return false;
            Hit hit = hitTest(e.getX(), e.getY());
            if (hit != null && (hit.pos != startPos || Math.abs(hit.offset - startOff) >= 1)) {
                endPos = hit.pos;
                endOff = hit.offset;
                applyCrossBlockSelection();
                return true;
            }
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            draggingPointer = false;
        }
        return false;
    }

    @Override
    public void onTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_MOVE && draggingPointer) {
            Hit hit = hitTest(e.getX(), e.getY());
            if (hit != null && (hit.pos != endPos || hit.offset != endOff)) {
                endPos = hit.pos;
                endOff = hit.offset;
                applyCrossBlockSelection();
            }
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            draggingPointer = false;
        }
    }

    @Override
    public void onRequestDisallowInterceptTouchEvent(boolean disallowIntercept) {}

    private void applyCrossBlockSelection() {
        if (startPos < 0 || endPos < 0) return;
        int p0 = startPos, o0 = startOff, p1 = endPos, o1 = endOff;
        if (p0 > p1 || (p0 == p1 && o0 > o1)) {
            int tp = p0; p0 = p1; p1 = tp;
            int to = o0; o0 = o1; o1 = to;
        }
        Map<String, int[]> ranges = new HashMap<>();
        StringBuilder sb = new StringBuilder();
        for (int pos = p0; pos <= p1; pos++) {
            UiBlock b = adapter.getBlock(pos);
            if (b == null) continue;
            String txt = SafeBlockBinder.safeFallbackText(b);
            if (txt.isEmpty()) continue;
            int s = pos == p0 ? Math.max(0, Math.min(txt.length(), o0)) : 0;
            int e = pos == p1 ? Math.max(s, Math.min(txt.length(), o1)) : txt.length();
            if (e > s) {
                ranges.put(b.blockId(), new int[] { s, e });
                if (sb.length() > 0) sb.append('\n');
                sb.append(txt, s, e);
            }
        }
        selectedTextCache = sb.toString();
        adapter.setSelectionRanges(ranges);
        if (onSelectionStateChanged != null) onSelectionStateChanged.run();
    }

    private record Hit(int pos, int offset) {}

    private Hit hitTest(float rvX, float rvY) {
        View child = recyclerView.findChildViewUnder(rvX, rvY);
        if (child == null) return null;
        int pos = recyclerView.getChildAdapterPosition(child);
        if (pos == RecyclerView.NO_POSITION) return null;
        if (adapter.getBlock(pos) == null) return null;
        ParagraphTextView ptv = findParagraphTextView(child);
        if (ptv == null) return null;
        recyclerView.getLocationInWindow(rvLoc);
        ptv.getLocationInWindow(tvLoc);
        float localX = (rvLoc[0] + rvX) - tvLoc[0];
        float localY = (rvLoc[1] + rvY) - tvLoc[1];
        int off = ptv.charOffsetAt(localX, localY);
        return off >= 0 ? new Hit(pos, off) : null;
    }

    private static ParagraphTextView findParagraphTextView(View v) {
        if (v instanceof ParagraphTextView ptv) return ptv;
        if (v instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                ParagraphTextView hit = findParagraphTextView(vg.getChildAt(i));
                if (hit != null) return hit;
            }
        }
        return null;
    }
}

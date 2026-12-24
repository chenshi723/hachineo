package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.view.ViewGroup;
import android.widget.TextView;

/**
 * 固定尺寸文本控件：在已布局且 LayoutParams 尺寸锁定时（width=MATCH_PARENT 且 height>0），
 * 将 setText() 内部触发的 requestLayout() 隔离为局部 invalidate()，避免顶栏变更牵连整棵视图树同步重排。
 */
public final class IsolatedTextView extends TextView {
    private boolean isolateRelayout;

    public IsolatedTextView(Context ctx) {
        super(ctx);
    }

    /** 纯 JVM 可测隔离条件判定。 */
    public static boolean canIsolateTextRelayout(
            boolean laidOut, boolean hasLayout, int width, int height, int lpWidth, int lpHeight) {
        return laidOut && hasLayout && width > 0 && height > 0
            && lpWidth == ViewGroup.LayoutParams.MATCH_PARENT
            && lpHeight > 0;
    }

    @Override
    public void setText(CharSequence text, BufferType type) {
        ViewGroup.LayoutParams lp = getLayoutParams();
        boolean isolate = lp != null && canIsolateTextRelayout(
            isLaidOut(), getLayout() != null, getWidth(), getHeight(), lp.width, lp.height);
        isolateRelayout = isolate;
        try {
            super.setText(text, type);
        } finally {
            isolateRelayout = false;
        }
    }

    @Override
    public void requestLayout() {
        if (isolateRelayout) {
            invalidate();
            return;
        }
        super.requestLayout();
    }
}

package ha.chi.neo.ui.chat.core;

import androidx.recyclerview.widget.ListUpdateCallback;

import java.util.function.IntSupplier;

/**
 * 前置插入感知 ListUpdateCallback 包装：
 * - 记录批内 insert/remove/move/change 操作计数，供 O(1) 单次纯插入（Prepend / Tail Append）边界判定；
 * - 保留 pureTopPrepend 判定逻辑，确保翻旧页不中断 144Hz fling 惯性。
 */
public final class PrependAwareUpdateCallback implements ListUpdateCallback {
    private final ListUpdateCallback delegate;
    private final IntSupplier onBeforeCommitDispatch;

    private boolean batchStarted;
    private int anchorPreCommitPos = -1;
    private boolean insertedAtZero;
    private boolean disruptedAtTop;
    private int insertOps;
    private int removeOps;
    private int moveOps;
    private int changeOps;
    private int lastInsertPos = -1;
    private int lastInsertCount;

    public PrependAwareUpdateCallback(ListUpdateCallback delegate, IntSupplier onBeforeCommitDispatch) {
        this.delegate = delegate;
        this.onBeforeCommitDispatch = onBeforeCommitDispatch;
    }

    public void reset() {
        batchStarted = false;
        anchorPreCommitPos = -1;
        insertedAtZero = false;
        disruptedAtTop = false;
        insertOps = 0;
        removeOps = 0;
        moveOps = 0;
        changeOps = 0;
        lastInsertPos = -1;
        lastInsertCount = 0;
    }

    public boolean isSinglePureInsert() {
        return insertOps == 1 && removeOps == 0 && moveOps == 0 && changeOps == 0;
    }

    public int lastInsertPos() {
        return lastInsertPos;
    }

    public int lastInsertCount() {
        return lastInsertCount;
    }

    public record BatchSnapshot(boolean pureTopPrepend, boolean singlePureInsert, int insertPos, int insertCount) {}

    public boolean consumePureTopPrepend() {
        return consumeBatchSnapshot().pureTopPrepend();
    }

    /** 原子读取本批纯前插与单次纯插入边界信息并复位，避免先 reset 导致 O(1) 用户气泡快路径失效。 */
    public BatchSnapshot consumeBatchSnapshot() {
        BatchSnapshot snap = new BatchSnapshot(
            insertedAtZero && !disruptedAtTop,
            isSinglePureInsert(),
            lastInsertPos,
            lastInsertCount
        );
        reset();
        return snap;
    }

    private void ensureBatchStarted() {
        if (!batchStarted) {
            batchStarted = true;
            anchorPreCommitPos = onBeforeCommitDispatch != null ? onBeforeCommitDispatch.getAsInt() : -1;
        }
    }

    @Override
    public void onInserted(int position, int count) {
        ensureBatchStarted();
        if (count > 0) {
            insertOps++;
            lastInsertPos = position;
            lastInsertCount = count;
            if (position == 0) insertedAtZero = true;
            else if (anchorPreCommitPos >= 0 && position <= anchorPreCommitPos) disruptedAtTop = true;
        }
        if (delegate != null) delegate.onInserted(position, count);
    }

    @Override
    public void onRemoved(int position, int count) {
        ensureBatchStarted();
        if (count > 0) {
            removeOps++;
            if ((anchorPreCommitPos >= 0 && position <= anchorPreCommitPos) || position == 0) disruptedAtTop = true;
        }
        if (delegate != null) delegate.onRemoved(position, count);
    }

    @Override
    public void onMoved(int fromPosition, int toPosition) {
        ensureBatchStarted();
        moveOps++;
        int a = anchorPreCommitPos;
        if (a >= 0 ? (fromPosition <= a || toPosition <= a) : (fromPosition == 0 || toPosition == 0)) {
            disruptedAtTop = true;
        }
        if (delegate != null) delegate.onMoved(fromPosition, toPosition);
    }

    @Override
    public void onChanged(int position, int count, Object payload) {
        ensureBatchStarted();
        if (count > 0) {
            changeOps++;
        }
        if (delegate != null) delegate.onChanged(position, count, payload);
    }
}

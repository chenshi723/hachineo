package ha.chi.neo.ui.chat.core;

import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.model.AgMarkBlock;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.MathBlock;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.MsgProseBlock;
import ha.chi.neo.ui.model.NoteBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.TableBlock;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolPageBlock;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UserBubbleClusterBlock;
import ha.chi.neo.ui.model.UserImageGridBlock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;

/**
 * ChatAdapter 积木视图类型常量、分派、标签、RecycledViewPool 容量配置与零 HashMap 用户气泡边界变更计算。
 */
public final class ChatViewTypes {
    public static final int VT_UNKNOWN      = 0;
    public static final int VT_MSG_HEADER   = 1;
    public static final int VT_PARAGRAPH    = 2;
    public static final int VT_MSG_PROSE    = 3;
    public static final int VT_CODE         = 4;
    public static final int VT_TABLE        = 5;
    public static final int VT_MATH         = 6;
    public static final int VT_IMAGE        = 7;
    public static final int VT_TOOL_GROUP   = 8;
    public static final int VT_PERM_CARD    = 9;
    public static final int VT_NOTE         = 10;
    public static final int VT_DIVIDER      = 11;
    public static final int VT_MSG_FOOTER   = 12;
    public static final int VT_PARA_USER    = 13;
    public static final int VT_PARA_HEADING = 14;
    public static final int VT_PARA_LIST    = 15;
    public static final int VT_PARA_QUOTE   = 16;
    public static final int VT_LIVE_FOOTER  = 17;
    public static final int VT_USER_BUBBLE_CLUSTER = 18;
    public static final int VT_USER_IMAGE_GRID     = 19;
    public static final int VT_AG_MARK             = 20;
    public static final int VT_TOOL_STEP_ROW       = 21;
    public static final int VT_TOOL_PAGE           = 22;
    public static final int VT_MERMAID             = 23;

    private ChatViewTypes() {}

    /** 纯 JVM 可测：仅闭合的 mermaid 围栏代码块切换至原生画布渲染（流式生成期间保持普通代码块零重排）。 */
    public static boolean isRenderableMermaidBlock(CodeBlock cb) {
        return cb != null && cb.closed() && "mermaid".equalsIgnoreCase(cb.lang().trim());
    }

    /** 纯 JVM 可测段落子视图类型分流（隔离 user / heading / list / quote / body 复用池）。 */
    public static int paragraphViewType(String role, String variant) {
        if ("quote".equals(variant)) return VT_PARA_QUOTE;
        if ("user".equals(role)) return VT_PARA_USER;
        if ("heading".equals(variant)) return VT_PARA_HEADING;
        if ("list".equals(variant) || "task".equals(variant)) return VT_PARA_LIST;
        return VT_PARAGRAPH;
    }

    public static int viewTypeFor(UiBlock b) {
        if (b instanceof MsgHeaderBlock) return VT_MSG_HEADER;
        if (b instanceof UserBubbleClusterBlock) return VT_USER_BUBBLE_CLUSTER;
        if (b instanceof UserImageGridBlock) return VT_USER_IMAGE_GRID;
        if (b instanceof ParagraphBlock pb) return paragraphViewType(pb.role(), pb.variant());
        if (b instanceof MsgProseBlock) return VT_MSG_PROSE;
        if (b instanceof CodeBlock cb) return isRenderableMermaidBlock(cb) ? VT_MERMAID : VT_CODE;
        if (b instanceof TableBlock) return VT_TABLE;
        if (b instanceof MathBlock) return VT_MATH;
        if (b instanceof ImageBlock) return VT_IMAGE;
        if (b instanceof ToolGroupBlock) return VT_TOOL_GROUP;
        if (b instanceof ToolStepRowBlock) return VT_TOOL_STEP_ROW;
        if (b instanceof ToolPageBlock) return VT_TOOL_PAGE;
        if (b instanceof PermCardBlock) return VT_PERM_CARD;
        if (b instanceof NoteBlock) return VT_NOTE;
        if (b instanceof DividerBlock) return VT_DIVIDER;
        if (b instanceof MsgFooterBlock) return VT_MSG_FOOTER;
        if (b instanceof AgMarkBlock) return VT_AG_MARK;
        return VT_UNKNOWN;
    }

    public static String typeLabel(int vt) {
        return switch (vt) {
            case VT_MSG_HEADER   -> "msg_header";
            case VT_PARAGRAPH    -> "paragraph";
            case VT_PARA_USER    -> "para_user";
            case VT_PARA_HEADING -> "para_heading";
            case VT_PARA_LIST    -> "para_list";
            case VT_PARA_QUOTE   -> "para_quote";
            case VT_MSG_PROSE    -> "msg_prose";
            case VT_CODE       -> "code";
            case VT_MERMAID    -> "mermaid";
            case VT_TABLE      -> "table";
            case VT_MATH       -> "math";
            case VT_IMAGE      -> "image";
            case VT_TOOL_GROUP -> "tool_group";
            case VT_TOOL_STEP_ROW -> "tool_step_row";
            case VT_TOOL_PAGE     -> "tool_page";
            case VT_PERM_CARD  -> "perm_card";
            case VT_NOTE       -> "note";
            case VT_DIVIDER    -> "divider";
            case VT_MSG_FOOTER -> "msg_footer";
            case VT_LIVE_FOOTER -> "live_footer";
            case VT_USER_BUBBLE_CLUSTER -> "user_bubble_cluster";
            case VT_USER_IMAGE_GRID -> "user_image_grid";
            case VT_AG_MARK      -> "ag_mark";
            default            -> "unknown";
        };
    }

    public static void configurePool(RecyclerView.RecycledViewPool pool) {
        if (pool == null) return;
        pool.setMaxRecycledViews(VT_PARAGRAPH, 32);
        pool.setMaxRecycledViews(VT_PARA_LIST, 24);
        pool.setMaxRecycledViews(VT_PARA_USER, 16);
        pool.setMaxRecycledViews(VT_PARA_HEADING, 16);
        pool.setMaxRecycledViews(VT_PARA_QUOTE, 12);
        pool.setMaxRecycledViews(VT_MSG_PROSE, 16);
        pool.setMaxRecycledViews(VT_IMAGE, 12);
        pool.setMaxRecycledViews(VT_TOOL_GROUP, 12);
        pool.setMaxRecycledViews(VT_TOOL_STEP_ROW, 28);
        pool.setMaxRecycledViews(VT_TOOL_PAGE, 4);
        pool.setMaxRecycledViews(VT_MSG_HEADER, 12);
        pool.setMaxRecycledViews(VT_MSG_FOOTER, 12);
        pool.setMaxRecycledViews(VT_CODE, 10);
        pool.setMaxRecycledViews(VT_MERMAID, 6);
        pool.setMaxRecycledViews(VT_NOTE, 10);
        pool.setMaxRecycledViews(VT_TABLE, 8);
        pool.setMaxRecycledViews(VT_MATH, 8);
        pool.setMaxRecycledViews(VT_DIVIDER, 8);
        pool.setMaxRecycledViews(VT_PERM_CARD, 6);
        pool.setMaxRecycledViews(VT_LIVE_FOOTER, 2);
        pool.setMaxRecycledViews(VT_USER_BUBBLE_CLUSTER, 12);
        pool.setMaxRecycledViews(VT_USER_IMAGE_GRID, 8);
        pool.setMaxRecycledViews(VT_AG_MARK, 8);
    }

    static boolean isUserBubbleParagraph(UiBlock block) {
        return block instanceof ParagraphBlock pb
            && "user".equals(pb.role())
            && !"quote".equals(pb.variant())
            && !pb.msgId().isEmpty();
    }

    static boolean isUserAttachment(UiBlock block) {
        if (block instanceof ImageBlock img) return "user".equals(img.role());
        if (block instanceof NoteBlock nb) return "user".equals(nb.role()) && nb.text().startsWith("📎 ");
        return false;
    }

    /** 纯 JVM 可测用户附件前置重排：将同一用户 msgId 尾随的 ImageBlock / "📎 " NoteBlock 移至正文与底栏之前。 */
    public static List<UiBlock> reorderUserAttachmentsBeforeText(List<UiBlock> blocks) {
        if (blocks == null || blocks.size() < 2) return blocks;
        int n = blocks.size();
        List<UiBlock> out = null;
        int i = 0;
        while (i < n) {
            UiBlock first = blocks.get(i);
            String mid = first == null ? "" : first.msgId();
            if (mid.isEmpty() || !"user".equals(first.role())) {
                if (out != null) out.add(first);
                i++;
                continue;
            }
            int j = i + 1;
            while (j < n) {
                UiBlock b = blocks.get(j);
                if (b == null || !mid.equals(b.msgId()) || !"user".equals(b.role())) break;
                j++;
            }
            boolean seenBody = false;
            boolean needsReorder = false;
            for (int k = i; k < j; k++) {
                UiBlock b = blocks.get(k);
                if (b instanceof MsgHeaderBlock || b instanceof MsgFooterBlock) continue;
                if (isUserAttachment(b)) {
                    if (seenBody) { needsReorder = true; break; }
                } else {
                    seenBody = true;
                }
            }
            if (!needsReorder) {
                if (out != null) {
                    for (int k = i; k < j; k++) out.add(blocks.get(k));
                }
            } else {
                if (out == null) {
                    out = new ArrayList<>(n);
                    for (int p = 0; p < i; p++) out.add(blocks.get(p));
                }
                for (int k = i; k < j; k++) if (blocks.get(k) instanceof MsgHeaderBlock) out.add(blocks.get(k));
                for (int k = i; k < j; k++) if (isUserAttachment(blocks.get(k))) out.add(blocks.get(k));
                for (int k = i; k < j; k++) {
                    UiBlock b = blocks.get(k);
                    if (!(b instanceof MsgHeaderBlock) && !(b instanceof MsgFooterBlock) && !isUserAttachment(b)) {
                        out.add(b);
                    }
                }
                for (int k = i; k < j; k++) if (blocks.get(k) instanceof MsgFooterBlock) out.add(blocks.get(k));
            }
            i = j;
        }
        return out == null ? blocks : Collections.unmodifiableList(out);
    }

    /** 纯 JVM 可测用户气泡与紧凑图片组标记计算（同用户 msgId >= 4 张图片置 GROUP_COMPACT_USER_IMAGES）。 */
    public static int computeUserBubbleGroupFlags(List<UiBlock> list, int position) {
        if (list == null || position < 0 || position >= list.size()) return BlockBindContext.GROUP_NONE;
        UiBlock cur = list.get(position);
        if (cur instanceof ImageBlock img && "user".equals(img.role()) && !img.msgId().isEmpty()) {
            String msgId = img.msgId();
            int imgCount = 1;
            for (int k = position - 1; k >= 0; k--) {
                UiBlock prev = list.get(k);
                if (prev == null || !msgId.equals(prev.msgId())) break;
                if (prev instanceof ImageBlock pi && "user".equals(pi.role())) imgCount++;
            }
            for (int k = position + 1; k < list.size(); k++) {
                UiBlock next = list.get(k);
                if (next == null || !msgId.equals(next.msgId())) break;
                if (next instanceof ImageBlock ni && "user".equals(ni.role())) imgCount++;
            }
            return imgCount >= 4
                ? BlockBindContext.GROUP_COMPACT_USER_IMAGES
                : BlockBindContext.GROUP_NONE;
        }
        if (!isUserBubbleParagraph(cur)) return BlockBindContext.GROUP_NONE;
        String msgId = cur.msgId();
        int flags = BlockBindContext.GROUP_NONE;
        if (position > 0 && isUserBubbleParagraph(list.get(position - 1)) && msgId.equals(list.get(position - 1).msgId())) {
            flags |= BlockBindContext.GROUP_JOIN_PREV;
        }
        if (position + 1 < list.size() && isUserBubbleParagraph(list.get(position + 1)) && msgId.equals(list.get(position + 1).msgId())) {
            flags |= BlockBindContext.GROUP_JOIN_NEXT;
        }
        return flags;
    }

    /** 纯 JVM 可测便捷重载：返回用户气泡合并标记发生变化的当前列表索引列表。 */
    public static List<Integer> collectChangedUserBubbleIndices(
        List<UiBlock> prevList,
        List<UiBlock> cur,
        boolean isSinglePureInsert,
        int insertPos,
        int insertCount
    ) {
        List<Integer> changed = new ArrayList<>();
        collectChangedUserBubbleIndices(prevList, cur, isSinglePureInsert, insertPos, insertCount, changed::add);
        return changed;
    }

    /**
     * 零 HashMap 收集用户气泡合并标记变化索引：
     * - Case 0（任一为空）：O(1) 返回；
     * - Case 1（单次纯插入，覆盖 100% Prepend 与 Tail Append）：O(1) 最多检查 insert 两侧 2 个边界项，0 分配；
     * - Case 2（多操作/删除/移动/修改回退）：公共前缀/后缀窄窗扫描（无 HashMap）。
     */
    public static void collectChangedUserBubbleIndices(
        List<UiBlock> prevList,
        List<UiBlock> cur,
        boolean isSinglePureInsert,
        int insertPos,
        int insertCount,
        IntConsumer onChanged
    ) {
        if (prevList == null || cur == null || prevList.isEmpty() || cur.isEmpty() || onChanged == null) return;
        int oldSize = prevList.size();
        int newSize = cur.size();

        if (isSinglePureInsert) {
            int leftIdx = insertPos - 1;
            if (leftIdx >= 0 && leftIdx < oldSize && leftIdx < newSize && isUserBubbleParagraph(cur.get(leftIdx))) {
                int oldFlags = computeUserBubbleGroupFlags(prevList, leftIdx);
                int newFlags = computeUserBubbleGroupFlags(cur, leftIdx);
                if (oldFlags != newFlags) onChanged.accept(leftIdx);
            }
            int rightIdx = insertPos + insertCount;
            int oldRightIdx = insertPos;
            if (rightIdx >= 0 && rightIdx < newSize && oldRightIdx >= 0 && oldRightIdx < oldSize
                    && isUserBubbleParagraph(cur.get(rightIdx))) {
                int oldFlags = computeUserBubbleGroupFlags(prevList, oldRightIdx);
                int newFlags = computeUserBubbleGroupFlags(cur, rightIdx);
                if (oldFlags != newFlags) onChanged.accept(rightIdx);
            }
            return;
        }

        int prefix = 0;
        while (prefix < oldSize && prefix < newSize && Objects.equals(prevList.get(prefix), cur.get(prefix))) {
            prefix++;
        }
        if (prefix == oldSize && prefix == newSize) return;

        int oldTail = oldSize - 1;
        int newTail = newSize - 1;
        while (oldTail >= prefix && newTail >= prefix && Objects.equals(prevList.get(oldTail), cur.get(newTail))) {
            oldTail--;
            newTail--;
        }

        int newStart = Math.max(0, prefix - 1);
        int newEnd = Math.min(newSize - 1, newTail + 1);
        int oldStart = Math.max(0, prefix - 1);
        int oldEnd = Math.min(oldSize - 1, oldTail + 1);

        for (int i = newStart; i <= newEnd; i++) {
            UiBlock curBlock = cur.get(i);
            if (!isUserBubbleParagraph(curBlock)) continue;
            String bid = curBlock.blockId();
            if (bid.isEmpty()) continue;
            int oldIdx = -1;
            for (int j = oldStart; j <= oldEnd; j++) {
                UiBlock prevBlock = prevList.get(j);
                if (prevBlock != null && bid.equals(prevBlock.blockId())) {
                    oldIdx = j;
                    break;
                }
            }
            if (oldIdx >= 0 && isUserBubbleParagraph(prevList.get(oldIdx))) {
                int oldFlags = computeUserBubbleGroupFlags(prevList, oldIdx);
                int newFlags = computeUserBubbleGroupFlags(cur, i);
                if (oldFlags != newFlags) onChanged.accept(i);
            }
        }
    }
}

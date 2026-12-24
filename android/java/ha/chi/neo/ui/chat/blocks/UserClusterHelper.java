package ha.chi.neo.ui.chat.blocks;

import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UserBubbleClusterBlock;
import ha.chi.neo.ui.model.UserImageGridBlock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 纯 JVM 用户同条消息聚簇辅助类（零 Android 依赖、零同级 Binder 引用）：
 * - 将同用户 msgId 下连续 >= 2 个正文/标题/列表/任务段落聚簇为单个 UserBubbleClusterBlock；
 * - 将同用户 msgId 下连续 >= 2 张图片聚簇为单个 UserImageGridBlock（最多 5 列紧凑网格）。
 */
public final class UserClusterHelper {
    private UserClusterHelper() {}

    public static boolean isClusterableUserParagraph(UiBlock b) {
        if (!(b instanceof ParagraphBlock pb)) return false;
        if (!"user".equals(pb.role()) || pb.msgId().isEmpty()) return false;
        String v = pb.variant();
        return "body".equals(v) || "heading".equals(v) || "list".equals(v) || "task".equals(v);
    }

    public static boolean isClusterableUserImage(UiBlock b) {
        return b instanceof ImageBlock img && "user".equals(img.role()) && !img.msgId().isEmpty();
    }

    public static List<UiBlock> clusterUserBlocks(List<UiBlock> blocks) {
        if (blocks == null || blocks.size() < 2) return blocks;
        int n = blocks.size();
        List<UiBlock> out = null;
        int i = 0;
        while (i < n) {
            UiBlock cur = blocks.get(i);
            if (isClusterableUserParagraph(cur)) {
                String msgId = cur.msgId();
                int j = i + 1;
                while (j < n && isClusterableUserParagraph(blocks.get(j)) && msgId.equals(blocks.get(j).msgId())) {
                    j++;
                }
                if (j - i >= 2) {
                    if (out == null) {
                        out = new ArrayList<>(n);
                        for (int p = 0; p < i; p++) out.add(blocks.get(p));
                    }
                    List<ParagraphBlock> items = new ArrayList<>(j - i);
                    for (int k = i; k < j; k++) items.add((ParagraphBlock) blocks.get(k));
                    String cid = cur.blockId().isEmpty() ? ("ucluster:" + msgId + ":" + i) : (cur.blockId() + "#cluster");
                    out.add(new UserBubbleClusterBlock(cid, msgId, "user", items));
                } else if (out != null) {
                    out.add(cur);
                }
                i = j;
            } else if (isClusterableUserImage(cur)) {
                String msgId = cur.msgId();
                int j = i + 1;
                while (j < n && isClusterableUserImage(blocks.get(j)) && msgId.equals(blocks.get(j).msgId())) {
                    j++;
                }
                if (j - i >= 2) {
                    if (out == null) {
                        out = new ArrayList<>(n);
                        for (int p = 0; p < i; p++) out.add(blocks.get(p));
                    }
                    List<ImageBlock> imgs = new ArrayList<>(j - i);
                    for (int k = i; k < j; k++) imgs.add((ImageBlock) blocks.get(k));
                    String gid = cur.blockId().isEmpty() ? ("ugrid:" + msgId + ":" + i) : (cur.blockId() + "#grid");
                    out.add(new UserImageGridBlock(gid, msgId, "user", imgs));
                } else if (out != null) {
                    out.add(cur);
                }
                i = j;
            } else {
                if (out != null) out.add(cur);
                i++;
            }
        }
        return out == null ? blocks : Collections.unmodifiableList(out);
    }
}

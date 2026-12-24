package ha.chi.neo.ui.model;

import java.util.List;

/** 用户连续多图聚合网格块（客户端最多 5 列紧凑网格聚簇目标）。 */
public record UserImageGridBlock(
    String blockId,
    String msgId,
    String role,
    List<ImageBlock> images
) implements UiBlock {
    public UserImageGridBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = role == null || role.isEmpty() ? "user" : role;
        images = images == null ? List.of() : List.copyOf(images);
    }

    @Override public String blockType() { return "user_image_grid"; }

    @Override
    public String fallbackPlainText() {
        if (images.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < images.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(images.get(i).fallbackPlainText());
        }
        return sb.toString();
    }
}

package ha.chi.neo.ui.chat.contract;

import android.content.Context;
import android.view.View;

import ha.chi.neo.ui.model.UiBlock;

import java.util.List;

/** 每类聊天积木的纯接口绑定契约（护栏 1：彻底消灭 core 与 blocks 循环依赖）。 */
public interface BlockBinder<B extends UiBlock, V extends View> {
    V createContentView(Context ctx);

    void bind(V view, B block, BlockBindContext ctx);

    default void bindPayload(V view, B block, List<Object> payloads, BlockBindContext ctx) {
        bind(view, block, ctx);
    }

    default void unbind(V view) {}
}

package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 输入草稿映射与附件清单编解码器（零 Android 依赖）。
 */
public final class ComposerDraftCodec {
    private ComposerDraftCodec() {}

    public static String encodeDraftMap(Map<String, ComposerModels.DraftSlot> drafts) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (drafts != null) {
            for (Map.Entry<String, ComposerModels.DraftSlot> e : drafts.entrySet()) {
                ComposerModels.DraftSlot d = e.getValue();
                if (d == null) continue;
                Map<String, Object> dm = new LinkedHashMap<>();
                dm.put("text", d.text());
                dm.put("att", encodeAttachments(d.attachments()));
                dm.put("at", d.at());
                if (d.lost() != null) dm.put("lost", encodeLost(d.lost()));
                if (d.pendingLost().size() > 1) {
                    List<Object> arr = new ArrayList<>(d.pendingLost().size());
                    for (ComposerModels.LostSlot ls : d.pendingLost()) arr.add(encodeLost(ls));
                    dm.put("lostList", arr);
                }
                root.put(e.getKey(), dm);
            }
        }
        return JsonWriter.stringify(root);
    }

    private static Map<String, Object> encodeLost(ComposerModels.LostSlot ls) {
        Map<String, Object> lm = new LinkedHashMap<>();
        lm.put("text", ls.text());
        lm.put("att", encodeAttachments(ls.attachments()));
        lm.put("at", ls.at());
        lm.put("idem", ls.idem());
        return lm;
    }

    private static ComposerModels.LostSlot decodeLost(Map<String, Object> lm) {
        return new ComposerModels.LostSlot(
            MiniJson.str(lm, "text", ""),
            decodeAttachments(MiniJson.asArr(lm.get("att"))),
            MiniJson.numLong(lm, "at", 0L),
            MiniJson.str(lm, "idem", "")
        );
    }

    public static Map<String, ComposerModels.DraftSlot> decodeDraftMap(String json) {
        Map<String, ComposerModels.DraftSlot> out = new LinkedHashMap<>();
        if (json == null || json.isEmpty()) return out;
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        for (Map.Entry<String, Object> e : root.entrySet()) {
            Map<String, Object> dm = MiniJson.asObj(e.getValue());
            List<ComposerModels.LostSlot> lostList = new ArrayList<>();
            for (Object o : MiniJson.asArr(dm.get("lostList"))) {
                if (o instanceof Map<?, ?>) lostList.add(decodeLost(MiniJson.asObj(o)));
            }
            ComposerModels.LostSlot lost = dm.get("lost") instanceof Map<?, ?>
                ? decodeLost(MiniJson.asObj(dm.get("lost"))) : null;
            out.put(e.getKey(), new ComposerModels.DraftSlot(
                MiniJson.str(dm, "text", ""),
                decodeAttachments(MiniJson.asArr(dm.get("att"))),
                MiniJson.numLong(dm, "at", 0L),
                lost,
                lostList
            ));
        }
        return out;
    }

    private static List<Object> encodeAttachments(List<ComposerModels.AttachmentItem> list) {
        List<Object> arr = new ArrayList<>(list.size());
        for (ComposerModels.AttachmentItem a : list) {
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("path", a.path());
            am.put("name", a.name());
            am.put("kind", a.kind());
            am.put("size", a.size());
            am.put("big", a.big());
            arr.add(am);
        }
        return arr;
    }

    private static List<ComposerModels.AttachmentItem> decodeAttachments(List<Object> arr) {
        List<ComposerModels.AttachmentItem> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> am = MiniJson.asObj(o);
            String path = MiniJson.str(am, "path", "");
            if (path.isEmpty()) continue;
            out.add(new ComposerModels.AttachmentItem(
                path,
                MiniJson.str(am, "name", ""),
                MiniJson.str(am, "kind", ""),
                MiniJson.numLong(am, "size", 0L),
                MiniJson.bool(am, "big", false)
            ));
        }
        return out;
    }
}

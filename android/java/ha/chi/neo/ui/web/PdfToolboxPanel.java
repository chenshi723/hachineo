package ha.chi.neo.ui.web;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PdfToolRequest;
import ha.chi.neo.ui.model.PdfToolRequest.Operation;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.net.ToolGatewayClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Native form for the existing PDF job service; closing monitoring never deletes or overwrites files. */
public final class PdfToolboxPanel extends ToolPanel {
    public interface Selection { void choose(String folder, Consumer<List<String>> selected); }
    public interface Jobs {
        String latest();
        void remember(String id);
    }
    private final ToolGatewayClient api;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "native-pdf-jobs"));
    private final Runnable poll = this::poll;
    private final Selection choose;
    private final Consumer<String> openOutput;
    private final Consumer<String> shareOutput;
    private final Jobs jobs;
    private final String folder;
    private final LinearLayout form, selected, output, controls;
    private final Spinner operation, angle, quality, dpi, format;
    private final EditText pages, dest;
    private final View pageField, angleField, qualityField, dpiField, formatField;
    private final Button start, add, cancel;
    private final TextView retry, requirements;
    private final List<String> files = new ArrayList<>();
    private Map<String, Object> available = Map.of();
    private String job = "";
    private boolean busy, running, probing, disposed;
    private int errors;

    public PdfToolboxPanel(Context context, NativeTheme theme, String file, String directory, Jobs jobs, Runnable close,
                           Selection choose, Consumer<String> openOutput) {
        this(context, theme, file, directory, jobs, close, choose, openOutput, null);
    }

    public PdfToolboxPanel(Context context, NativeTheme theme, String file, String directory, Jobs jobs, Runnable close,
                           Selection choose, Consumer<String> openOutput, Consumer<String> shareOutput) {
        super(context, theme, NativeTheme.t("PDF 工具箱"), close);
        this.choose = choose; this.openOutput = openOutput; this.shareOutput = shareOutput; this.jobs = jobs;
        folder = PdfToolRequest.file(file) ? WorkspaceFiles.parent(file) : PdfToolRequest.absolute(directory) ? directory : "";
        if (PdfToolRequest.file(file)) files.add(file);
        api = new ToolGatewayClient(context);
        retry = action(UiCopy.retry(), UiCopy.retry(), () -> { if (running) poll(); else probe(); });
        retry.setVisibility(GONE);
        var scroll = new ScrollView(context);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        form = stack(); form.setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(14));
        scroll.addView(form); body.addView(scroll);
        form.addView(label(NativeTheme.t("文件只在本机处理，不会覆盖原文件。")));
        var labels = new ArrayList<String>();
        for (Operation op : Operation.values()) labels.add(NativeTheme.t(op.label()));
        operation = choices(labels);
        field(NativeTheme.t("操作"), operation);
        requirements = label(""); form.addView(requirements);
        selected = stack(); form.addView(selected);
        add = button(NativeTheme.t("选择 PDF…"), this::chooseFiles); form.addView(add);
        pages = edit("1-3,5", "", 4000);
        pageField = field(NativeTheme.t("页码（留空选全部）"), pages);
        angle = choices(List.of("90°", "180°", "270°")); angleField = field(NativeTheme.t("旋转角度"), angle);
        quality = choices(List.of(NativeTheme.t("电子书"), NativeTheme.t("小文件"), NativeTheme.t("打印")));
        qualityField = field(NativeTheme.t("压缩质量"), quality);
        dpi = choices(List.of("72 DPI", "150 DPI")); dpiField = field(NativeTheme.t("分辨率"), dpi);
        format = choices(List.of("PNG", "JPEG")); formatField = field(NativeTheme.t("图片格式"), format);
        dest = edit("/…/pdf-result", folder.isEmpty() ? "" : folder + "/pdf-" + System.currentTimeMillis(), 4096);
        field(NativeTheme.t("输出文件夹（新建）"), dest);
        controls = new LinearLayout(context); form.addView(controls);
        start = button(NativeTheme.t("开始处理"), this::start); controls.addView(start);
        cancel = button(NativeTheme.t("取消任务"), this::cancel); controls.addView(cancel);
        output = stack(); form.addView(output);
        operation.setSelection(files.isEmpty() ? 0 : 1);
        operation.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onNothingSelected(AdapterView<?> parent) { refreshControls(); }
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { refreshControls(); }
        });
        renderFiles(); refreshControls();
        String latest = jobs.latest();
        if (PdfToolRequest.jobId(latest)) { job = latest; running = true; refreshControls(); poll(); }
        probe();
    }

    private void chooseFiles() {
        if (busy || running) return;
        choose.choose(folder, paths -> {
            if (disposed || running || busy) return;
            for (String path : paths) if (PdfToolRequest.file(path) && files.size() < 20 && !files.contains(path)) files.add(path);
            if (files.size() > 1) operation.setSelection(Operation.MERGE.ordinal());
            renderFiles(); refreshControls();
        });
    }

    private void renderFiles() {
        selected.removeAllViews();
        if (files.isEmpty()) selected.addView(label(NativeTheme.t("请选择 PDF 文件")));
        for (int i = 0; i < files.size(); i++) {
            int index = i;
            var row = new LinearLayout(getContext());
            var title = label((i + 1) + ". " + WorkspaceFiles.name(files.get(i)));
            title.setSingleLine(); title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            title.setTooltipText(files.get(i));
            row.addView(title, new LinearLayout.LayoutParams(0, theme.dp(44), 1));
            var up = button("↑", () -> move(index)); up.setContentDescription(NativeTheme.t("上移"));
            up.setMinWidth(theme.dp(40)); up.setMinimumWidth(theme.dp(40));
            up.setEnabled(i > 0 && !busy && !running); row.addView(up);
            var remove = button("×", () -> { if (!busy && !running) { files.remove(index); renderFiles(); refreshControls(); } });
            remove.setMinWidth(theme.dp(40)); remove.setMinimumWidth(theme.dp(40));
            remove.setContentDescription(NativeTheme.t("移除")); remove.setEnabled(!busy && !running); row.addView(remove);
            selected.addView(row);
        }
    }

    private void move(int from) {
        if (from <= 0 || busy || running) return;
        files.add(from - 1, files.remove(from)); renderFiles();
    }

    private Operation op() { return Operation.values()[Math.max(0, operation.getSelectedItemPosition())]; }
    private void refreshControls() {
        Operation op = op();
        pageField.setVisibility(op.needsPages() ? VISIBLE : GONE);
        angleField.setVisibility(op == Operation.ROTATE ? VISIBLE : GONE);
        qualityField.setVisibility(op == Operation.COMPRESS ? VISIBLE : GONE);
        dpiField.setVisibility(op == Operation.IMAGES ? VISIBLE : GONE);
        formatField.setVisibility(dpiField.getVisibility());
        boolean editable = !running && !busy;
        for (View v : List.of(operation, add, pages, angle, quality, dpi, format, dest)) v.setEnabled(editable);
        cancel.setVisibility(running ? VISIBLE : GONE); cancel.setEnabled(running && !busy);
        Object missing = available.get(op.id());
        boolean installed = missing instanceof List<?> list && list.isEmpty();
        start.setEnabled(editable && installed && (op == Operation.MERGE ? files.size() >= 2 : files.size() == 1));
        String needs = probing ? UiCopy.loading() : missing instanceof List<?> list && !list.isEmpty()
            ? NativeTheme.t("主力网关未安装此操作所需的 PDF 工具") : "";
        requirements.setText(needs);
        requirements.setVisibility(needs.isEmpty() ? GONE : VISIBLE);
    }

    private void probe() {
        probing = true; retry.setVisibility(GONE); refreshControls();
        request("GET", "/api/pdf/tools", null, reply -> {
            probing = false;
            available = reply != null && reply.ok() ? MiniJson.asObj(reply.object().get("operations")) : Map.of();
            if (!running && !busy) {
                status(available.isEmpty() ? UiCopy.readFailed() : "");
                if (available.isEmpty()) retry.setVisibility(VISIBLE);
            }
            refreshControls();
        });
    }

    private void start() {
        if (busy || running || !start.isEnabled()) return;
        Map<String, Object> body;
        try {
            body = new PdfToolRequest(op(), files, dest.getText().toString().trim(), pages.getText().toString(),
                90 * (angle.getSelectedItemPosition() + 1), List.of("ebook", "screen", "printer").get(quality.getSelectedItemPosition()),
                dpi.getSelectedItemPosition() == 0 ? 72 : 150, format.getSelectedItemPosition() == 0 ? "png" : "jpeg").body();
        } catch (IllegalArgumentException problem) { status(error(problem.getMessage())); return; }
        busy = true; output.removeAllViews(); retry.setVisibility(GONE);
        status(NativeTheme.t("正在处理 PDF…"));
        renderFiles(); refreshControls();
        request("POST", "/api/pdf/start", body, reply -> {
            busy = false;
            if (reply == null || !reply.ok() || !PdfToolRequest.jobId(MiniJson.str(reply.object(), "id", ""))) {
                status(reply == null ? NativeTheme.t("未确认是否已开始处理，请先检查输出文件夹。") : error(MiniJson.str(reply.object(), "error", "")));
                renderFiles(); refreshControls(); return;
            }
            job = MiniJson.str(reply.object(), "id", ""); jobs.remember(job);
            applyJob(reply.object());
        });
    }

    private void poll() {
        ui.removeCallbacks(poll);
        if (disposed || !PdfToolRequest.jobId(job)) return;
        retry.setVisibility(GONE);
        String id = job;
        request("GET", "/api/pdf/job?id=" + id, null, reply -> {
            if (!job.equals(id)) return;
            if (reply != null && reply.ok() && id.equals(MiniJson.str(reply.object(), "id", ""))) { errors = 0; applyJob(reply.object()); return; }
            if (reply != null && reply.status() == 404) {
                job = ""; jobs.remember(""); running = false;
                status(NativeTheme.t("没有找到这次 PDF 任务")); renderFiles(); refreshControls();
            } else if (++errors < 5) ui.postDelayed(poll, 1000L * errors);
            else { errors = 0; status(NativeTheme.t("读取任务状态失败，处理可能仍在继续。")); retry.setVisibility(VISIBLE); }
        });
    }

    private void cancel() {
        if (!running || busy || !PdfToolRequest.jobId(job)) return;
        busy = true; refreshControls();
        ui.removeCallbacks(poll);
        request("POST", "/api/pdf/cancel", Map.of("id", job), reply -> {
            busy = false; refreshControls();
            if (reply == null || !reply.ok()) status(NativeTheme.t("未确认是否取消，正在查询…"));
            poll();
        });
    }

    private void applyJob(Map<String, Object> reply) {
        String state = MiniJson.str(reply, "state", "");
        running = state.equals("running");
        status(switch (state) {
            case "running" -> NativeTheme.t("正在处理 PDF…");
            case "done" -> NativeTheme.t("处理完成");
            case "cancelled" -> UiCopy.cancelled();
            default -> error(MiniJson.str(reply, "code", ""));
        });
        output.removeAllViews();
        if (state.equals("done")) results(reply);
        renderFiles(); refreshControls();
        if (running && !busy) { ui.removeCallbacks(poll); ui.postDelayed(poll, 1000); }
    }

    private void results(Map<String, Object> reply) {
        String parent = MiniJson.str(reply, "dest", "");
        if (!PdfToolRequest.absolute(parent)) return;
        output.addView(label(parent));
        if (MiniJson.bool(reply, "warning", false)) output.addView(label(NativeTheme.t("压缩后没有变小，原文件仍保留。")));
        output.addView(button(NativeTheme.t("前往结果文件夹"), () -> openOutput.accept(parent + "/")));
        int count = 0;
        for (Object item : MiniJson.asArr(reply.get("outputs"))) {
            String path = MiniJson.str(MiniJson.asObj(item), "path", "");
            if (!PdfToolRequest.absolute(path) || !WorkspaceFiles.parent(path).equals(parent)) continue;
            if (++count > 100) break;
            if (shareOutput != null) {
                var row = new LinearLayout(getContext());
                row.setOrientation(HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                TextView primary = PdfToolRequest.file(path)
                    ? button(WorkspaceFiles.name(path), () -> openOutput.accept(path))
                    : label(WorkspaceFiles.name(path));
                primary.setSingleLine();
                primary.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(primary, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
                Button shareBtn = button(NativeTheme.t("分享"), () -> shareOutput.accept(path));
                var slp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                slp.setMarginStart(theme.dp(6));
                row.addView(shareBtn, slp);
                output.addView(row);
            } else if (PdfToolRequest.file(path)) {
                output.addView(button(WorkspaceFiles.name(path), () -> openOutput.accept(path)));
            } else {
                output.addView(label(WorkspaceFiles.name(path)));
            }
        }
    }

    private void request(String method, String path, Map<String, ?> data, Consumer<ToolGatewayClient.Reply> callback) {
        io.execute(() -> {
            ToolGatewayClient.Reply result;
            try { result = api.json(method, path, data, 12000); }
            catch (IOException error) { result = null; }
            if (path.equals("/api/pdf/start") && result != null && result.ok()) {
                String id = MiniJson.str(result.object(), "id", "");
                // Retain only the minted ID, not a view or transport, even if close races a successful response.
                if (PdfToolRequest.jobId(id)) jobs.remember(id);
            }
            var reply = result;
            ui.post(() -> { if (!disposed) callback.accept(reply); });
        });
    }

    private String error(String code) {
        return switch (code) {
            case "files" -> NativeTheme.t("一次最多合并 20 份 PDF，其他操作只选一份。");
            case "pages" -> NativeTheme.t("页码不正确，请使用 1-3,5 这样的格式，并检查总页数。");
            case "destination" -> NativeTheme.t("请填写可写位置下尚不存在的输出文件夹。");
            case "destination-exists" -> NativeTheme.t("已经有同名的文件或文件夹");
            case "busy" -> NativeTheme.t("已有 PDF 任务正在处理，请稍后再试。");
            case "missing-tools" -> NativeTheme.t("主力网关未安装此操作所需的 PDF 工具");
            default -> NativeTheme.t("PDF 无法处理，请确认文件未损坏且没有密码。");
        };
    }

    private LinearLayout stack() { var box = new LinearLayout(getContext()); box.setOrientation(VERTICAL); return box; }
    private View field(String caption, View view) {
        var box = stack(); var title = label(caption);
        title.setPadding(0, theme.dp(6), 0, 0); box.addView(title); box.addView(view); form.addView(box); return box;
    }
    private Button button(String caption, Runnable click) {
        var button = new Button(getContext()); button.setText(caption); button.setAllCaps(false);
        button.setOnClickListener(v -> click.run()); return button;
    }
    private EditText edit(String hint, String current, int limit) {
        var input = new EditText(getContext()); input.setSingleLine(); input.setTextSize(14);
        input.setTextColor(theme.fg); input.setHintTextColor(theme.fgSub);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        input.setHint(hint); input.setText(current); return input;
    }
    private Spinner choices(List<String> options) {
        var selector = new Spinner(getContext());
        var rows = new ArrayAdapter<>(getContext(), android.R.layout.simple_spinner_dropdown_item, options);
        selector.setAdapter(rows); return selector;
    }
    @Override public void destroy() {
        if (disposed) return;
        disposed = true; ui.removeCallbacksAndMessages(null); api.close(); io.shutdownNow();
    }
}

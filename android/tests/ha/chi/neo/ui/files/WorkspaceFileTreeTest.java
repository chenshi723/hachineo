package ha.chi.neo.ui.files;

import android.app.Dialog;
import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.drawer.DrawerDialogs;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.shell.NativeImageLoader;
import ha.chi.neo.ui.theme.ThemeAnchorBounds;
import ha.chi.neo.ui.theme.ThemeAnchorMenu;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.web.BrowserWebViewHelper;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/** Host-JVM behavior tests for the tree and per-pane DialogHolder lifecycle; does not instantiate RecyclerView. */
public final class WorkspaceFileTreeTest {
    private static int passed;
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        passed++;
    }
    private static WorkspaceFiles.Directory folder(String path, WorkspaceFiles.Entry... children) {
        return new WorkspaceFiles.Directory(path, WorkspaceFiles.parent(path), List.of(children), List.of(), false);
    }
    private static WorkspaceFiles.Entry dir(String name) { return new WorkspaceFiles.Entry(name, true, "dir"); }
    private static WorkspaceFiles.Entry file(String name) { return new WorkspaceFiles.Entry(name, false, "text"); }

    private static final class FakeDialogHandle implements WorkspaceFileDialogs.DialogHolder.Handle {
        boolean showing;
        int showCalls;
        int dismissCalls;
        final boolean syncOnDismiss;
        final boolean failOnShow;
        Runnable onDismissListener;

        FakeDialogHandle(boolean syncOnDismiss, boolean failOnShow, boolean initiallyShowing) {
            this.syncOnDismiss = syncOnDismiss;
            this.failOnShow = failOnShow;
            this.showing = initiallyShowing;
        }

        @Override public boolean isShowing() { return showing; }
        @Override public void show() {
            showCalls++;
            if (failOnShow) throw new IllegalStateException("window token invalid");
            showing = true;
        }
        @Override public void dismiss() {
            dismissCalls++;
            showing = false;
            if (syncOnDismiss && onDismissListener != null) onDismissListener.run();
        }
        @Override public void setOnDismiss(Runnable onDismiss) { this.onDismissListener = onDismiss; }
        void fireLateOnDismiss() {
            showing = false;
            if (onDismissListener != null) onDismissListener.run();
        }
    }

    private static void assertNoStaticDialogFields(Class<?> cls) {
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            Class<?> t = f.getType();
            check(!Dialog.class.isAssignableFrom(t) && t != WorkspaceFileDialogs.DialogHolder.class,
                cls.getSimpleName() + " must not hold static/global dialog field: " + f.getName());
        }
    }

    private static void assertInstanceDialogHolderField(Class<?> cls, boolean forbidRawDialogField) {
        int holderCount = 0;
        for (Field f : cls.getDeclaredFields()) {
            Class<?> t = f.getType();
            if (t == WorkspaceFileDialogs.DialogHolder.class) {
                check(!Modifier.isStatic(f.getModifiers()) && Modifier.isFinal(f.getModifiers()),
                    cls.getSimpleName() + "." + f.getName() + " must be per-pane instance final DialogHolder");
                holderCount++;
            }
            if (forbidRawDialogField) {
                check(!Dialog.class.isAssignableFrom(t),
                    cls.getSimpleName() + " must not retain raw Dialog field: " + f.getName());
            }
        }
        check(holderCount == 1, cls.getSimpleName() + " must own exactly one per-pane DialogHolder");
    }

    private static void testR112DialogHolderLifecycleContracts() throws Exception {
        // 1. 脏稿确认：打开后一次性结算，先关窗再执行回调，阻止连点与同窗次按钮并点
        WorkspaceFileDialogs.DialogHolder viewerDialogs = new WorkspaceFileDialogs.DialogHolder();
        Object dirtyTok = new Object();
        FakeDialogHandle dirtyDlg = new FakeDialogHandle(true, false, false);
        AtomicInteger saveHits = new AtomicInteger();
        AtomicInteger discardHits = new AtomicInteger();
        boolean[] dismissedBeforeAction = { false };
        Runnable onSave = viewerDialogs.guardToken(dirtyTok, saveHits::incrementAndGet);
        Runnable onDiscard = viewerDialogs.guardToken(dirtyTok, () -> {
            dismissedBeforeAction[0] = !viewerDialogs.isShowing() && !dirtyDlg.isShowing();
            discardHits.incrementAndGet();
        });
        long e1 = viewerDialogs.openHandle(dirtyDlg, dirtyTok, true);
        check(e1 > 0 && viewerDialogs.isShowing() && viewerDialogs.isActiveToken(dirtyTok) && dirtyDlg.showCalls == 1,
            "dirty confirm dialog opens and tracks active token");
        onDiscard.run();
        onDiscard.run();
        onSave.run();
        check(dismissedBeforeAction[0], "guarded confirm dismisses dialog before invoking action");
        check(discardHits.get() == 1 && saveHits.get() == 0 && !viewerDialogs.isShowing(),
            "dirty dialog guarded buttons are one-shot and mutually exclusive across buttons");

        // 2. 取消切换：显式取消 / Back 与外部 dismiss 均清空弹窗并废止悬挂回调，脏稿状态不被改写
        Object switchTok = new Object();
        FakeDialogHandle switchDlg = new FakeDialogHandle(true, false, false);
        AtomicInteger switchConfirmed = new AtomicInteger();
        Runnable onConfirmSwitch = viewerDialogs.guardToken(switchTok, switchConfirmed::incrementAndGet);
        viewerDialogs.openHandle(switchDlg, switchTok, true);
        check(viewerDialogs.dismissIfShowing(), "Back/Cancel dismisses active dirty switch dialog");
        check(!viewerDialogs.dismissIfShowing(), "second dismissIfShowing returns false when no dialog open");
        onConfirmSwitch.run();
        check(switchConfirmed.get() == 0 && switchDlg.dismissCalls == 1 && !viewerDialogs.isActiveToken(switchTok),
            "cancelling switch leaves dirty draft untouched and blocks dangling confirm callback");

        Object backTok = new Object();
        FakeDialogHandle backDlg = new FakeDialogHandle(false, false, false);
        AtomicInteger backConfirmHits = new AtomicInteger();
        Runnable onBackConfirm = viewerDialogs.guardToken(backTok, backConfirmHits::incrementAndGet);
        viewerDialogs.openHandle(backDlg, backTok, true);
        long epochBeforeExtDismiss = viewerDialogs.epoch();
        backDlg.fireLateOnDismiss();
        onBackConfirm.run();
        check(!viewerDialogs.isShowing() && !viewerDialogs.isActiveToken(backTok)
            && viewerDialogs.epoch() > epochBeforeExtDismiss && backConfirmHits.get() == 0,
            "external dismiss (hardware Back / outside tap) invalidates active token and blocks callback");

        // 3. 重开与异步晚到 onDismiss 竞态：新弹窗不被旧窗晚到 onDismiss 误清，链式重开与 show 异常可恢复
        Object tokOld = new Object(), tokNew = new Object();
        FakeDialogHandle dlgOld = new FakeDialogHandle(false, false, false);
        FakeDialogHandle dlgNew = new FakeDialogHandle(false, false, false);
        AtomicInteger oldHits = new AtomicInteger(), newHits = new AtomicInteger();
        Runnable cbOld = viewerDialogs.guardToken(tokOld, oldHits::incrementAndGet);
        Runnable cbNew = viewerDialogs.guardToken(tokNew, newHits::incrementAndGet);
        viewerDialogs.openHandle(dlgOld, tokOld, true);
        viewerDialogs.openHandle(dlgNew, tokNew, true);
        check(dlgOld.dismissCalls == 1 && viewerDialogs.isShowing() && viewerDialogs.isActiveToken(tokNew),
            "reopening dialog dismisses previous dialog and activates new token");
        dlgOld.fireLateOnDismiss();
        cbOld.run();
        check(viewerDialogs.isShowing() && viewerDialogs.isActiveToken(tokNew) && oldHits.get() == 0,
            "late onDismiss from previous dialog must not clear reopened dialog or fire stale callback");
        cbNew.run();
        check(newHits.get() == 1 && !viewerDialogs.isShowing() && dlgNew.dismissCalls == 1,
            "reopened dialog callback fires cleanly after old dialog late onDismiss");

        // 3b. 回调内链式重开（例如保存冲突弹出新框）
        Object tokChain1 = new Object(), tokChain2 = new Object();
        FakeDialogHandle dlgChain1 = new FakeDialogHandle(false, false, false);
        FakeDialogHandle dlgChain2 = new FakeDialogHandle(false, false, false);
        AtomicInteger chain2Hits = new AtomicInteger();
        Runnable cbChain2 = viewerDialogs.guardToken(tokChain2, chain2Hits::incrementAndGet);
        Runnable cbChain1 = viewerDialogs.guardToken(tokChain1, () -> viewerDialogs.openHandle(dlgChain2, tokChain2, true));
        viewerDialogs.openHandle(dlgChain1, tokChain1, true);
        cbChain1.run();
        dlgChain1.fireLateOnDismiss();
        check(viewerDialogs.isShowing() && viewerDialogs.isActiveToken(tokChain2),
            "chained dialog opened inside guarded callback survives previous dialog's late onDismiss");
        cbChain2.run();
        check(chain2Hits.get() == 1 && !viewerDialogs.isShowing(), "chained dialog settles cleanly");

        // 3c. show() 异常回滚，且后续重开不受污染
        Object tokFail = new Object(), tokRecover = new Object();
        FakeDialogHandle dlgFail = new FakeDialogHandle(true, true, false);
        AtomicInteger failHits = new AtomicInteger(), recoverHits = new AtomicInteger();
        Runnable cbFail = viewerDialogs.guardToken(tokFail, failHits::incrementAndGet);
        boolean threw = false;
        long epochBeforeFail = viewerDialogs.epoch();
        try {
            viewerDialogs.openHandle(dlgFail, tokFail, true);
        } catch (IllegalStateException expected) {
            threw = true;
        }
        cbFail.run();
        check(threw && !viewerDialogs.isShowing() && !viewerDialogs.isActiveToken(tokFail)
            && viewerDialogs.epoch() > epochBeforeFail && failHits.get() == 0,
            "show() failure rolls back active dialog, advances epoch, and invalidates guarded callback");
        FakeDialogHandle dlgRecover = new FakeDialogHandle(true, false, false);
        Runnable cbRecover = viewerDialogs.guardToken(tokRecover, recoverHits::incrementAndGet);
        viewerDialogs.openHandle(dlgRecover, tokRecover, true);
        cbRecover.run();
        check(recoverHits.get() == 1 && !viewerDialogs.isShowing(), "holder recovers cleanly after show() failure");

        // 4. 销毁与每 pane 独立隔离：销毁 A 页仅清 A 页弹窗并拒绝迟到窗/回调，不影响 B 页；新建 pane 重开互不干扰
        WorkspaceFileDialogs.DialogHolder editorDialogs = new WorkspaceFileDialogs.DialogHolder();
        Object tokViewer = new Object(), tokEditor = new Object();
        FakeDialogHandle dlgViewer = new FakeDialogHandle(true, false, false);
        FakeDialogHandle dlgEditor = new FakeDialogHandle(true, false, false);
        AtomicInteger viewerAfterDestroyHits = new AtomicInteger(), editorHits = new AtomicInteger();
        Runnable cbViewer = viewerDialogs.guardToken(tokViewer, viewerAfterDestroyHits::incrementAndGet);
        Runnable cbEditor = editorDialogs.guardToken(tokEditor, editorHits::incrementAndGet);
        viewerDialogs.openHandle(dlgViewer, tokViewer, true);
        editorDialogs.openHandle(dlgEditor, tokEditor, true);
        viewerDialogs.destroy();
        cbViewer.run();
        check(viewerDialogs.isDestroyed() && !viewerDialogs.isShowing() && dlgViewer.dismissCalls == 1
            && viewerAfterDestroyHits.get() == 0,
            "destroying pane A closes pane A dialog and blocks its dangling callbacks");
        check(!editorDialogs.isDestroyed() && editorDialogs.isShowing() && editorDialogs.isActiveToken(tokEditor),
            "destroying pane A never closes pane B's independent dialog");
        FakeDialogHandle lateShowDlg = new FakeDialogHandle(true, false, false);
        FakeDialogHandle lateTrackedDlg = new FakeDialogHandle(true, false, true);
        check(viewerDialogs.openHandle(lateShowDlg, new Object(), true) == -1L && lateShowDlg.showCalls == 0,
            "destroyed holder rejects new show() dialogs");
        check(viewerDialogs.openHandle(lateTrackedDlg, new Object(), false) == -1L
            && lateTrackedDlg.dismissCalls == 1 && !lateTrackedDlg.isShowing(),
            "destroyed holder immediately dismisses already-shown late tracked dialog");
        cbEditor.run();
        check(editorHits.get() == 1 && !editorDialogs.isShowing(), "pane B dialog remains fully functional");
        editorDialogs.destroy();

        WorkspaceFileDialogs.DialogHolder reopenedPaneDialogs = new WorkspaceFileDialogs.DialogHolder();
        Object tokReopened = new Object();
        FakeDialogHandle dlgReopened = new FakeDialogHandle(true, false, false);
        AtomicInteger reopenedHits = new AtomicInteger();
        Runnable cbReopened = reopenedPaneDialogs.guardToken(tokReopened, reopenedHits::incrementAndGet);
        reopenedPaneDialogs.openHandle(dlgReopened, tokReopened, true);
        cbReopened.run();
        check(!reopenedPaneDialogs.isDestroyed() && reopenedHits.get() == 1,
            "reopening a fresh pane creates an independent clean DialogHolder");

        // 5. 结构与源码契约：每 pane 独立持有 final DialogHolder，无全局静态弹窗，退出/切换/销毁均清理
        assertNoStaticDialogFields(WorkspaceFileDialogs.class);
        assertNoStaticDialogFields(WorkspaceEditorPane.class);
        assertNoStaticDialogFields(WorkspaceViewerPanel.class);
        assertNoStaticDialogFields(WorkspaceFilesController.class);
        assertInstanceDialogHolderField(WorkspaceEditorPane.class, true);
        assertInstanceDialogHolderField(WorkspaceViewerPanel.class, true);
        assertInstanceDialogHolderField(WorkspaceFilesController.class, true);

        String editorSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceEditorPane.java"));
        String viewerSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceViewerPanel.java"));
        check(editorSrc.contains("dialogs.destroy()") && editorSrc.contains("onDetachedFromWindow()")
            && editorSrc.contains("dialogs.dismiss()") && editorSrc.contains("dialogs.guard("),
            "WorkspaceEditorPane wires per-pane DialogHolder on switch, detach, destroy, and guarded callbacks");
        check(viewerSrc.contains("dialogs.destroy()") && viewerSrc.contains("onDetachedFromWindow()")
            && viewerSrc.contains("dialogs.dismissIfShowing()") && viewerSrc.contains("dialogs.guard("),
            "WorkspaceViewerPanel wires per-pane DialogHolder on Back, switch, detach, destroy, and guarded callbacks");
    }

    private static String renderBreadcrumbPreview(String path) {
        List<WorkspaceFiles.Crumb> list = WorkspaceFiles.pathSegments(path);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            WorkspaceFiles.Crumb c = list.get(i);
            check(!c.label().isEmpty() && !c.path().isEmpty(), "breadcrumb must have non-empty label/path for: " + path);
            if (WorkspaceFiles.needsCrumbSeparator(list, i)) sb.append(" / ");
            else if (i > 0) sb.append(' ');
            sb.append(c.label());
        }
        String rendered = sb.toString();
        check(!rendered.contains("/ /") && !rendered.contains("//"),
            "breadcrumb must never render duplicate slash separators for " + path + ", got: " + rendered);
        return rendered;
    }

    private static void testStoragePermissionAndBreadcrumbs() throws Exception {
        // 1. 共享外部存储路径判定（含边界防误判与自定义 externalStorageRoot）
        for (String ext : List.of(
            "/sdcard", "/sdcard/", "/sdcard/Pictures", "/sdcard/Pictures/Screenshots/",
            "/storage/emulated/0", "/storage/emulated/0/Download", "/storage/emulated/0/DCIM/Camera",
            "/storage/self/primary", "/storage/self/primary/Documents",
            "/mnt/sdcard", "/mnt/sdcard/Download", "//sdcard//Pictures/"
        )) {
            check(WorkspaceFiles.isExternalSharedPath(ext), "expected external shared path: " + ext);
        }
        check(WorkspaceFiles.isExternalSharedPath("/storage/emulated/10/Download", "/storage/emulated/10"),
            "custom externalStorageRoot matches child path");
        check(WorkspaceFiles.isExternalSharedPath("/storage/emulated/10", "/storage/emulated/10/"),
            "custom externalStorageRoot matches root with trailing slash");

        for (String nonExt : List.of(
            "/data/user/0/ha.chi.codnexture/files/home/workspace",
            "/data/data/ha.chi.neo/files/home/workspace",
            "/sdcard2", "/sdcard2/Pictures",
            "/storage/emulated/01", "/storage/emulated/01/Download",
            "/storage/self/primary2", "/mnt/sdcard2",
            "/", "", "sdcard/Pictures"
        )) {
            check(!WorkspaceFiles.isExternalSharedPath(nonExt), "must NOT treat non-shared path as external: " + nonExt);
        }
        check(!WorkspaceFiles.isExternalSharedPath(null), "null path is not external shared storage");
        check(!WorkspaceFiles.isExternalSharedPath("/storage/emulated/101/Download", "/storage/emulated/10"),
            "custom externalStorageRoot must enforce path segment boundary");
        check(!WorkspaceFiles.isExternalSharedPath("/data/user/0/ha.chi.codnexture/files/home/workspace", "/"),
            "bogus root externalStorageRoot '/' must not falsely flag private workspace");

        // 2. 双目标版本权限策略（targetSdk 36 vs targetSdk 28，API 28–36，无误报）
        check(WorkspaceFiles.needsAllFilesAccessMode(35, 36), "API 35 + targetSdk 36 requires all-files mode");
        check(!WorkspaceFiles.needsAllFilesAccessMode(35, 28), "API 35 + targetSdk 28 uses legacy storage mode");
        check(!WorkspaceFiles.needsAllFilesAccessMode(29, 36), "API 29 + targetSdk 36 uses legacy storage mode");

        check(!WorkspaceFiles.hasFullExternalStorageAccess(35, 36, false, true),
            "targetSdk 36 API 35 without MANAGE_EXTERNAL_STORAGE lacks full access even if READ is set");
        check(WorkspaceFiles.hasFullExternalStorageAccess(35, 36, true, false),
            "targetSdk 36 API 35 with MANAGE_EXTERNAL_STORAGE has full access");
        check(WorkspaceFiles.hasFullExternalStorageAccess(35, 28, false, true),
            "targetSdk 28 API 35 with READ_EXTERNAL_STORAGE has full access (no false banner)");
        check(!WorkspaceFiles.hasFullExternalStorageAccess(35, 28, false, false),
            "targetSdk 28 API 35 without READ_EXTERNAL_STORAGE lacks full access");
        check(WorkspaceFiles.hasFullExternalStorageAccess(35, 28, true, false),
            "targetSdk 28 API 35 with MANAGE_EXTERNAL_STORAGE also satisfies full access");
        check(WorkspaceFiles.hasFullExternalStorageAccess(29, 36, false, true),
            "API 29 with READ_EXTERNAL_STORAGE has full access");
        check(!WorkspaceFiles.hasFullExternalStorageAccess(29, 36, false, false),
            "API 29 without READ_EXTERNAL_STORAGE lacks full access");

        check(WorkspaceFiles.shouldShowStoragePermissionBanner("/sdcard/Pictures", "/storage/emulated/0", 35, 36, false, false),
            "banner shows on /sdcard/Pictures when sdk36 lacks all-files access");
        check(!WorkspaceFiles.shouldShowStoragePermissionBanner("/sdcard/Pictures", "/storage/emulated/0", 35, 36, true, false),
            "banner hides on /sdcard/Pictures once sdk36 grants all-files access");
        check(!WorkspaceFiles.shouldShowStoragePermissionBanner("/sdcard/Pictures", "/storage/emulated/0", 35, 28, false, true),
            "banner does NOT falsely show on sdk28 when READ_EXTERNAL_STORAGE is granted");
        check(WorkspaceFiles.shouldShowStoragePermissionBanner("/sdcard/Pictures", "/storage/emulated/0", 35, 28, false, false),
            "banner shows on sdk28 when READ_EXTERNAL_STORAGE is missing");
        check(!WorkspaceFiles.shouldShowStoragePermissionBanner(
            "/data/user/0/ha.chi.codnexture/files/home/workspace", "/storage/emulated/0", 35, 36, false, false),
            "banner NEVER shows inside private workspace");

        // 3. 面包屑分段与分隔符无双斜杠（/、/storage/emulated/0/Pictures、/data/user/0/...、尾斜杠、重复斜杠）
        check(WorkspaceFiles.pathSegments(null).isEmpty() && WorkspaceFiles.pathSegments("").isEmpty(),
            "empty/null paths produce empty breadcrumb list");

        List<WorkspaceFiles.Crumb> rootCrumbs = WorkspaceFiles.pathSegments("/");
        check(rootCrumbs.size() == 1 && "/".equals(rootCrumbs.get(0).label()) && "/".equals(rootCrumbs.get(0).path())
            && rootCrumbs.get(0).current() && !WorkspaceFiles.needsCrumbSeparator(rootCrumbs, 0),
            "root '/' produces single current crumb with no separator");
        check("/".equals(renderBreadcrumbPreview("/")), "root '/' renders cleanly as '/'");
        check("/".equals(renderBreadcrumbPreview("///")), "redundant slashes '///' collapse to single '/'");

        List<WorkspaceFiles.Crumb> extCrumbs = WorkspaceFiles.pathSegments("/storage/emulated/0/Pictures");
        check(extCrumbs.size() == 5
            && "/".equals(extCrumbs.get(0).label()) && "/".equals(extCrumbs.get(0).path())
            && "storage".equals(extCrumbs.get(1).label()) && "/storage".equals(extCrumbs.get(1).path())
            && "Pictures".equals(extCrumbs.get(4).label()) && "/storage/emulated/0/Pictures".equals(extCrumbs.get(4).path())
            && extCrumbs.get(4).current(),
            "external storage path segments are accurate without empty leading segments");
        check(!WorkspaceFiles.needsCrumbSeparator(extCrumbs, 0)
            && !WorkspaceFiles.needsCrumbSeparator(extCrumbs, 1)
            && WorkspaceFiles.needsCrumbSeparator(extCrumbs, 2)
            && WorkspaceFiles.needsCrumbSeparator(extCrumbs, 4),
            "separator omitted right after root '/' and present between subsequent segments");
        check("/ storage / emulated / 0 / Pictures".equals(renderBreadcrumbPreview("/storage/emulated/0/Pictures")),
            "external breadcrumb has zero '/ /' duplicate separator");
        check("/ storage / emulated / 0 / Pictures".equals(renderBreadcrumbPreview("/storage/emulated/0/Pictures/")),
            "trailing slash path produces identical clean breadcrumb");
        check("/ storage / emulated / 0 / Pictures".equals(renderBreadcrumbPreview("//storage//emulated///0/Pictures//")),
            "duplicate internal slashes produce clean breadcrumb");

        String privPath = "/data/user/0/ha.chi.codnexture/files/home/workspace";
        List<WorkspaceFiles.Crumb> privCrumbs = WorkspaceFiles.pathSegments(privPath);
        check(privCrumbs.size() == 8 && "/".equals(privCrumbs.get(0).label())
            && "workspace".equals(privCrumbs.get(7).label()) && privPath.equals(privCrumbs.get(7).path()),
            "private workspace path segments are exact");
        check("/ data / user / 0 / ha.chi.codnexture / files / home / workspace".equals(renderBreadcrumbPreview(privPath)),
            "private workspace breadcrumb renders cleanly without '/ /'");

        // 4. 源码契约：面包屑无双斜杠、快捷入口不固定 56dp 裁切、权限横幅与回前台自动刷新接线完备
        String chromeSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFilesChromeHelper.java"));
        String paneSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFilesPane.java"));
        String ctrlSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFilesController.java"));
        check(chromeSrc.contains("WorkspaceFiles.needsCrumbSeparator(")
            && !chromeSrc.contains("theme.dp(56)") && chromeSrc.contains("HorizontalScrollView"),
            "WorkspaceFilesChromeHelper uses needsCrumbSeparator and unclipped horizontal rootsScroll");
        check(paneSrc.contains("ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION")
            && paneSrc.contains("ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION")
            && paneSrc.contains("READ_EXTERNAL_STORAGE")
            && paneSrc.contains("onWindowFocusChanged") && paneSrc.contains("onWindowVisibilityChanged"),
            "WorkspaceFilesPane implements dual-target storage permission banner and resume hooks");
        check(ctrlSrc.contains("addBridgeReadyListener") && ctrlSrc.contains("removeBridgeReadyListener")
            && ctrlSrc.contains("onHostResumeCheck"),
            "WorkspaceFilesController refreshes on permission resume and gateway ready without listener leaks");

        // 5. beta05 审计收口 [P0-2 / P1-5 / P2-2 / P1-7]：双目标权限统一、重启旧网关防护、回退加载态不闪空目录、主题回切重绘与 32 MiB 本地图片上限
        String mainSrc = Files.readString(Path.of("android/java/ha/chi/neo/MainActivity.java"));
        String bridgeSrc = Files.readString(Path.of("android/java/ha/chi/neo/NativeHostBridge.java"));
        check(mainSrc.contains("WorkspaceFiles.hasFullExternalStorageAccess(")
            && mainSrc.contains("code == 3") && mainSrc.contains("NativeHostBridge.markGatewayRestarting()")
            && mainSrc.contains("clearDevkitRepairGuard()"),
            "MainActivity unifies dual-target storage predicate, handles code==3, marks gateway restarting, and clears repair guard on uninstall");
        check(bridgeSrc.contains("markGatewayRestarting") && bridgeSrc.contains("isStalePreRestartLocked"),
            "NativeHostBridge suppresses dying pre-restart gateway across proveGateway/notifyGatewayReady");
        check(!ctrlSrc.contains("if (lastStorageOk && WorkspaceFilesPane.needsAllFilesAccessMode(context))")
            && ctrlSrc.contains("if (lastStorageOk)")
            && ctrlSrc.contains("4000")
            && ctrlSrc.contains("if (reloadOnGatewayReady) { rootLoading = true; renderTree(); return; }")
            && ctrlSrc.contains("themeDirtyForTree"),
            "WorkspaceFilesController waits for post-restart bridgeReady on both targetSdk 28/36, preserves loading state on fallback error, and refreshes roots after preview theme switch");
        check(NativeImageLoader.maxImageBytes(false) == 32 * 1024 * 1024,
            "NativeImageLoader local /api/file image cap is 32 MiB");
        check(NativeImageLoader.maxImageBytes(true) == 12 * 1024 * 1024,
            "NativeImageLoader remote https:// image cap remains 12 MiB");
    }

    private static void testUnifiedNativeDialogStyleContracts() throws Exception {
        // 1. 新建/重命名文件名校验边界
        check(!WorkspaceFileDialogs.isValidFileName(null), "null filename is invalid");
        check(!WorkspaceFileDialogs.isValidFileName(""), "empty filename is invalid");
        check(!WorkspaceFileDialogs.isValidFileName("   "), "blank filename is invalid");
        check(!WorkspaceFileDialogs.isValidFileName("."), "dot filename is invalid");
        check(!WorkspaceFileDialogs.isValidFileName(".."), "dotdot filename is invalid");
        check(!WorkspaceFileDialogs.isValidFileName("a/b"), "filename containing slash is invalid");
        check(!WorkspaceFileDialogs.isValidFileName("/abs"), "leading slash filename is invalid");
        check(WorkspaceFileDialogs.isValidFileName("notes.md"), "normal ascii filename is valid");
        check(WorkspaceFileDialogs.isValidFileName("新建文档 (1).txt"), "cjk + space filename is valid");
        check(WorkspaceFileDialogs.isValidFileName(".gitignore"), "dotfile name is valid");
        check(WorkspaceFileDialogs.validateFileNameError("a/b").contains("/"), "slash filename reports specific slash error");
        check(!WorkspaceFileDialogs.validateFileNameError("a".repeat(256)).isEmpty(), "over-255-byte filename reports length error");

        // 1b. 重命名智能选区、双应用路径折叠（HachiNeo / Codnexture + 多用户 /data/user/10）与短名高亮定位
        check(WorkspaceFileDialogs.computeRenameSelectionEnd("report.md", false) == 6,
            "rename file selects stem excluding extension");
        check(WorkspaceFileDialogs.computeRenameSelectionEnd("pkg.tar.gz", false) == 3,
            "rename archive selects stem excluding compound .tar.gz extension");
        check(WorkspaceFileDialogs.computeRenameSelectionEnd(".gitignore", false) == 10,
            "rename dotfile selects full name");
        check(WorkspaceFileDialogs.computeRenameSelectionEnd("release.v2", true) == 10,
            "rename directory selects full name even with dot");
        check(WorkspaceFileDialogs.computeRenameSelectionEnd("Makefile", false) == 8,
            "rename extensionless file selects full name");

        // HachiNeo (codex=false)
        check("~/workspace/demo".equals(WorkspaceFileDialogs.compactDisplayPath("/data/data/ha.chi.neo/files/home/workspace/demo", false)),
            "compactDisplayPath(false) folds HachiNeo /data/data home prefix");
        check("~".equals(WorkspaceFileDialogs.compactDisplayPath("/data/user/0/ha.chi.neo/files/home/", false)),
            "compactDisplayPath(false) folds HachiNeo /data/user/0 home root");
        check("~/workspace".equals(WorkspaceFileDialogs.compactDisplayPath("/data/user/10/ha.chi.neo/files/home/workspace", false)),
            "compactDisplayPath(false) folds multi-user /data/user/10 HachiNeo home prefix");
        check("~/hachineo/apk".equals(WorkspaceFileDialogs.compactDisplayPath("/storage/emulated/0/hachineo/apk", false)),
            "compactDisplayPath(false) folds shared hachineo prefix");
        check("~/hachineo".equals(WorkspaceFileDialogs.compactDisplayPath("/sdcard/hachineo/", false)),
            "compactDisplayPath(false) folds /sdcard/hachineo root");
        check("/data/user/0/ha.chi.codnexture/files/home/w".equals(
                WorkspaceFileDialogs.compactDisplayPath("/data/user/0/ha.chi.codnexture/files/home/w", false)),
            "compactDisplayPath(false) never folds foreign Codnexture private path");

        // Codnexture (codex=true)
        check("~/workspace/demo".equals(WorkspaceFileDialogs.compactDisplayPath("/data/data/ha.chi.codnexture/files/home/workspace/demo", true)),
            "compactDisplayPath(true) folds Codnexture /data/data home prefix");
        check("~".equals(WorkspaceFileDialogs.compactDisplayPath("/data/user/0/ha.chi.codnexture/files/home/", true)),
            "compactDisplayPath(true) folds Codnexture /data/user/0 home root");
        check("~/notes".equals(WorkspaceFileDialogs.compactDisplayPath("/data/user/10/ha.chi.codnexture/files/home/notes", true)),
            "compactDisplayPath(true) folds multi-user /data/user/10 Codnexture home prefix");
        check("~/codnexture/apk".equals(WorkspaceFileDialogs.compactDisplayPath("/storage/emulated/0/codnexture/apk", true)),
            "compactDisplayPath(true) folds shared codnexture prefix");
        check("~/codnexture/out".equals(WorkspaceFileDialogs.compactDisplayPath("/sdcard/codnexture/out", true)),
            "compactDisplayPath(true) folds /sdcard/codnexture prefix");
        check("/data/user/0/ha.chi.neo/files/home/w".equals(
                WorkspaceFileDialogs.compactDisplayPath("/data/user/0/ha.chi.neo/files/home/w", true)),
            "compactDisplayPath(true) never folds foreign HachiNeo private path");
        check("/sdcard/hachineo/apk".equals(
                WorkspaceFileDialogs.compactDisplayPath("/storage/emulated/0/hachineo/apk", true)),
            "compactDisplayPath(true) does not fold foreign hachineo shared dir into ~/hachineo");
        check("/data/user/abc/ha.chi.neo/files/home".equals(
                WorkspaceFileDialogs.compactDisplayPath("/data/user/abc/ha.chi.neo/files/home", false)),
            "compactDisplayPath rejects non-digit /data/user/ segment");
        check("/data/data/ha.chi.neo/files/home2".equals(
                WorkspaceFileDialogs.compactDisplayPath("/data/data/ha.chi.neo/files/home2", false)),
            "compactDisplayPath enforces directory boundary after files/home");
        check("/sdcard/Download".equals(WorkspaceFileDialogs.compactDisplayPath("/storage/emulated/0/Download")),
            "compactDisplayPath shortens emulated sdcard root");

        // Active-engine 1-arg overload matches NativeHostBridge.isCodex() in both agy & codex test matrices
        boolean activeCodex = NativeHostBridge.isCodex();
        String activePkg = activeCodex ? "ha.chi.codnexture" : "ha.chi.neo";
        String activeShared = activeCodex ? "codnexture" : "hachineo";
        check("~/proj".equals(WorkspaceFileDialogs.compactDisplayPath("/data/user/10/" + activePkg + "/files/home/proj")),
            "compactDisplayPath(path) folds active engine multi-user private home");
        check(("~/" + activeShared + "/apk").equals(WorkspaceFileDialogs.compactDisplayPath("/storage/emulated/0/" + activeShared + "/apk")),
            "compactDisplayPath(path) folds active engine shared folder");

        // 1c. highlightSegment 精确定位：短文件名 "a" 必须命中引号内而非 "Permanently" 首字母
        String enTpl = "Permanently delete file \"{0}\"? This cannot be undone.";
        String enMsg = enTpl.replace("{0}", "a");
        int enIdx = WorkspaceFileDialogs.findHighlightStart(enTpl, enMsg, "a");
        check(enIdx == enMsg.indexOf("\"a\"") + 1 && enIdx > 10,
            "highlightSegment highlights quoted \"a\" instead of 'a' in Permanently: idx=" + enIdx);
        check(WorkspaceFileDialogs.findHighlightStart(null, enMsg, "a") == enMsg.indexOf("\"a\"") + 1,
            "highlightSegment quoted fallback also skips 'a' in Permanently when template is null");
        String zhTpl = "将永久删除文件「{0}」，无法恢复。";
        String zhMsg = zhTpl.replace("{0}", "文件");
        check(WorkspaceFileDialogs.findHighlightStart(zhTpl, zhMsg, "文件") == zhMsg.indexOf("「文件」") + 1,
            "highlightSegment highlights filename inside 「」 instead of earlier prefix word");
        String frTpl = "Supprimer définitivement le fichier « {0} » ? Cette action est irréversible.";
        String frMsg = frTpl.replace("{0}", "e");
        check(WorkspaceFileDialogs.findHighlightStart(frTpl, frMsg, "e") == frMsg.indexOf("« e »") + 2,
            "highlightSegment handles French guillemets for 1-char filename");
        String batchTpl = "Permanently delete {0} selected items? This cannot be undone.";
        check(WorkspaceFileDialogs.findHighlightStart(batchTpl, batchTpl.replace("{0}", "3"), "3") == 19,
            "highlightSegment locates batch count placeholder accurately");

        // 1d. ThemeCompactDialog 空白提交校验与 okBtn 禁用状态一致
        check(!ThemeCompactDialog.isSubmittableInput(null)
            && !ThemeCompactDialog.isSubmittableInput("")
            && !ThemeCompactDialog.isSubmittableInput("   \t\n")
            && ThemeCompactDialog.isSubmittableInput("ok"),
            "ThemeCompactDialog.isSubmittableInput rejects blank/whitespace inputs");

        // 2. ThemeCompactDialog 尺寸计算与 GoldenDialog.compact 完全一致
        check(ThemeCompactDialog.isWideScreen(2400, 2.5f) == FormControlsKit.GoldenDialog.isWideScreen(2400, 2.5f),
            "ThemeCompactDialog tablet breakpoint matches GoldenDialog");
        check(ThemeCompactDialog.isWideScreen(1080, 3.0f) == FormControlsKit.GoldenDialog.isWideScreen(1080, 3.0f),
            "ThemeCompactDialog phone breakpoint matches GoldenDialog");
        check(ThemeCompactDialog.computeCardWidthPx(2400, 2.5f, 420)
                == FormControlsKit.GoldenDialog.computeCardWidthPx(2400, 2.5f, 420, true),
            "ThemeCompactDialog tablet card width matches GoldenDialog.compact");
        check(ThemeCompactDialog.computeCardWidthPx(1080, 3.0f, 420)
                == FormControlsKit.GoldenDialog.computeCardWidthPx(1080, 3.0f, 420, true),
            "ThemeCompactDialog phone card width matches GoldenDialog.compact");
        check(ThemeCompactDialog.computeMaxHeightPx(1050, 1600, 120)
                == FormControlsKit.GoldenDialog.computeWideMaxHeightPx(1050, 1600, 120),
            "ThemeCompactDialog max height matches GoldenDialog golden ratio cap");

        // 3. 全量 ui/ 原生层源码防回归：除 ThemeDialogHelper 兼容底座外，禁止残留原生 AlertDialog
        Path uiRoot = Path.of("android/java/ha/chi/neo/ui");
        try (Stream<Path> walk = Files.walk(uiRoot)) {
            List<Path> javaFiles = walk.filter(p -> p.toString().endsWith(".java")).toList();
            check(!javaFiles.isEmpty(), "ui java tree must exist");
            for (Path p : javaFiles) {
                String rel = uiRoot.relativize(p).toString().replace('\\', '/');
                if ("theme/ThemeDialogHelper.java".equals(rel)) continue;
                String src = Files.readString(p);
                check(!src.contains("import android.app.AlertDialog;"),
                    rel + " must not import raw android.app.AlertDialog");
                check(!src.contains("new AlertDialog.Builder("),
                    rel + " must not construct raw AlertDialog.Builder");
                check(!src.contains("ThemeDialogHelper.alertBuilder("),
                    rel + " must not construct legacy alertBuilder dialog");
            }
        }

        // 4. 关键弹窗链路统一收口到 GoldenDialog / ThemeCompactDialog，且手机居中 / 平板贴行自适应
        String actionsSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFileActionsHelper.java"));
        String popoverSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFileMenuPopover.java"));
        String filesCtrlSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFilesController.java"));
        String archiveSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceArchivePanel.java"))
            + "\n" + Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceArchiveDialogs.java"));
        String browserSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/web/BrowserPaneChrome.java"));
        String pdfSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/shell/PdfFileChooser.java"));
        String pickerSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/shell/WorkspaceProjectPicker.java"));
        String termSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/web/TerminalPane.java"));
        String drawerSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/drawer/DrawerDialogs.java"));
        String composerSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/composer/ComposerPopups.java"));
        check(actionsSrc.contains("WorkspaceFileDialogs.buildActionMenu(")
            && actionsSrc.contains("WorkspaceFileMenuPopover.showActionMenu("),
            "file row menu supports adaptive popover on tablet and GoldenDialog on phone");
        check(popoverSrc.contains("ThemeAnchorMenu.build(")
            && popoverSrc.contains("WorkspaceFileDialogs.buildActionMenu(")
            && popoverSrc.contains("WorkspaceFileDialogs.buildSingleChoiceDialog("),
            "WorkspaceFileMenuPopover bridges ThemeAnchorMenu and GoldenDialog fallbacks");
        check(filesCtrlSrc.contains("dialogs.dismissIfShowing()") && filesCtrlSrc.contains("dialogs.destroy()")
            && filesCtrlSrc.contains("dialogs.dismissPopoverIfShowing()"),
            "WorkspaceFilesController wires DialogHolder on Back, geometry change, and destroy");
        check(archiveSrc.contains("WorkspaceFileMenuPopover.showSingleChoice(")
            && archiveSrc.contains("WorkspaceFileDialogs.buildMultiChoiceDialog("),
            "WorkspaceArchivePanel uses adaptive encoding popover and unified multi-choice dialog");
        check(browserSrc.contains("ThemeAnchorMenu.shouldUseAnchorPopover(")
            && browserSrc.contains("ThemeCompactDialog.create("),
            "BrowserPaneChrome preview overflow adapts between tablet popover and phone dialog");
        check(pdfSrc.contains("new FormControlsKit.GoldenDialog("), "PdfFileChooser uses GoldenDialog");
        check(pickerSrc.contains("FormControlsKit.GoldenDialog.compact("), "WorkspaceProjectPicker uses GoldenDialog.compact");
        check(termSrc.contains("ThemeCompactDialog.showConfirm("), "TerminalPane confirmFinish uses ThemeCompactDialog");
        check(drawerSrc.contains("ThemeCompactDialog.showInput(") && drawerSrc.contains("ThemeCompactDialog.showConfirm("),
            "DrawerDialogs uses ThemeCompactDialog for rename and confirm actions");
        check(composerSrc.contains("ThemeCompactDialog.showConfirm("), "ComposerPopups bypass confirm uses ThemeCompactDialog");
    }

    private static void testAdaptivePhoneTabletMenuContracts() throws Exception {
        // 1. 手机 (<680dp) vs 平板 (≥680dp) 自动分流断点
        check(!ThemeAnchorMenu.shouldUseAnchorPopover(1080, 3.0f, true),
            "phone 360dp stays centered modal card");
        check(!ThemeAnchorMenu.shouldUseAnchorPopover(1200, 2.5f, true),
            "narrow split-screen 480dp stays centered modal card");
        check(!ThemeAnchorMenu.shouldUseAnchorPopover(1697, 2.5f, true),
            "678.8dp just below 680dp breakpoint stays centered");
        check(ThemeAnchorMenu.shouldUseAnchorPopover(1700, 2.5f, true),
            "exact 680dp breakpoint enables anchored popover");
        check(WorkspaceFileMenuPopover.shouldUseAnchorPopover(2400, 2.5f, true),
            "tablet 960dp with attached anchor enables anchored popover");
        check(!WorkspaceFileMenuPopover.shouldUseAnchorPopover(2400, 2.5f, false),
            "tablet without attached anchor gracefully falls back to centered card");

        // 2. 浮窗宽度与贴行/贴按钮坐标计算（下方展开、底部自动上翻、右缘对齐、极端矮窗夹边）
        check(ThemeAnchorMenu.computePopoverWidthPx(2400, 2.5f, 264) == 660,
            "tablet popover width equals 264dp at 2.5x density");
        check(ThemeAnchorMenu.computePopoverWidthPx(500, 2.0f, 264) == 452,
            "popover width clamps to screenW - 24dp");

        ThemeAnchorMenu.AnchorPos below = ThemeAnchorMenu.computeAnchorPopupPosition(
            1620, 420, 740, 110, 660, 760, 2400, 1600, 30, 10);
        check(!below.flippedAbove() && below.x() == 1650 && below.y() == 540,
            "upper right-pane file row opens below row inside pane");

        ThemeAnchorMenu.AnchorPos above = ThemeAnchorMenu.computeAnchorPopupPosition(
            1620, 1280, 740, 110, 660, 760, 2400, 1600, 30, 10);
        check(above.flippedAbove() && above.x() == 1650 && above.y() == 510,
            "bottom file row auto-flips popover cleanly above row");

        ThemeAnchorMenu.AnchorPos btnRight = ThemeAnchorMenu.computeAnchorPopupPosition(
            2180, 150, 180, 84, 500, 540, 2400, 1600, 30, 10);
        check(!btnRight.flippedAbove() && btnRight.x() == 1860 && btnRight.x() + 500 == 2360 && btnRight.y() == 244,
            "narrow right-edge button right-aligns popover inward");

        ThemeAnchorMenu.AnchorPos btnLeft = ThemeAnchorMenu.computeAnchorPopupPosition(
            20, 120, 80, 80, 500, 400, 2400, 1600, 30, 10);
        check(!btnLeft.flippedAbove() && btnLeft.x() == 30 && btnLeft.y() == 210,
            "left-edge button clamps x strictly to left safe margin");

        ThemeAnchorMenu.AnchorPos tight = ThemeAnchorMenu.computeAnchorPopupPosition(
            1620, 400, 740, 80, 660, 760, 2400, 900, 30, 10);
        check(tight.y() >= 30 && tight.y() + 760 <= 900 - 30,
            "tall popover in short window clamps strictly inside vertical safe bounds");

        // 2b. Edge-to-edge / 挖孔 / 软键盘可见安全区平移与分屏窄窗宽度收敛
        ThemeAnchorBounds.VisibleBounds fallbackBounds = ThemeAnchorBounds.resolveVisibleBounds(0, 0, 0, 0, 0, 0, 2400, 1600);
        check(fallbackBounds.left() == 0 && fallbackBounds.top() == 0 && fallbackBounds.right() == 2400 && fallbackBounds.bottom() == 1600,
            "empty visibleDisplayFrame falls back safely to full window");
        ThemeAnchorBounds.VisibleBounds imeBounds = ThemeAnchorBounds.resolveVisibleBounds(40, 80, 2400, 960, 0, 0, 2400, 1600);
        check(imeBounds.left() == 40 && imeBounds.top() == 80 && imeBounds.bottom() == 960,
            "visible bounds preserve cutout/status/IME insets");
        ThemeAnchorMenu.AnchorPos aboveIme = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            1620, 800, 740, 100, 660, 500, imeBounds, 30, 10);
        check(aboveIme.flippedAbove() && aboveIme.y() == 290 && aboveIme.y() >= imeBounds.top() + 30
                && aboveIme.y() + 500 <= imeBounds.bottom() - 30,
            "popover auto-flips above anchor to avoid active IME");
        ThemeAnchorMenu.AnchorPos cutoutAvoid = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            10, 90, 80, 60, 500, 300, imeBounds, 30, 10);
        check(cutoutAvoid.x() == 70 && cutoutAvoid.y() == 160,
            "popover avoids left cutout inset + safe margin");
        ThemeAnchorBounds.VisibleBounds splitRight = ThemeAnchorBounds.resolveVisibleBounds(1920, 60, 2400, 1520, 1920, 0, 480, 1600);
        check(splitRight.left() == 0 && splitRight.top() == 60 && splitRight.right() == 480 && splitRight.bottom() == 1520,
            "split-screen right window translates visible frame by rootScreenX");
        check(ThemeAnchorBounds.clampCardWidth(660, splitRight, 24) == 432,
            "split-screen narrow window clamps effective card width to safe visible width");

        // 3. DialogHolder 浮窗 vs 居中弹窗生命周期隔离（几何变动只关浮窗，不误关输入弹窗）
        WorkspaceFileDialogs.DialogHolder holder = new WorkspaceFileDialogs.DialogHolder();
        FakeDialogHandle popHandle = new FakeDialogHandle(true, false, false);
        Object popToken = new Object();
        AtomicInteger actionCount = new AtomicInteger();
        holder.openHandle(popHandle, popToken, true, true);
        Runnable guarded = holder.guardToken(popToken, actionCount::incrementAndGet);
        check(holder.isShowing() && holder.isPopoverShowing(), "active popover tracked as popover");
        check(holder.dismissPopoverIfShowing() && !holder.isShowing() && !holder.isPopoverShowing(),
            "geometry change dismisses active popover");
        guarded.run();
        check(actionCount.get() == 0, "dismissed popover blocks stale guarded action");

        FakeDialogHandle dlgHandle = new FakeDialogHandle(true, false, false);
        holder.openHandle(dlgHandle, new Object(), true, false);
        check(holder.isShowing() && !holder.isPopoverShowing(), "centered dialog is not flagged as popover");
        check(!holder.dismissPopoverIfShowing() && holder.isShowing(),
            "geometry change must not dismiss centered input or confirm dialog");
        holder.destroy();
        check(!holder.isShowing() && holder.isDestroyed(), "destroy cleans up active dialog");

        // 4. 关键硬化源码契约：BadToken/泄漏兜底、自动收起监听、焦点竞态、双点守卫与懒 WebView 守卫
        String anchorMenuSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/ThemeAnchorMenu.java"));
        String anchorBoundsSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/ThemeAnchorBounds.java"));
        String controlsSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/ThemeDialogControls.java"));
        String compactSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/ThemeCompactDialog.java"));
        String popoverSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFileMenuPopover.java"));
        String fileDialogsSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceFileDialogs.java"));
        String browserHelperSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/web/BrowserWebViewHelper.java"));
        String browserPanelSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/web/BrowserToolPanel.java"));
        String browserChromeSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/web/BrowserPaneChrome.java"));
        String previewCtrlSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/web/BrowserPreviewController.java"));
        String drawerCtrlSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/shell/NativeDrawerController.java"));
        String pdfSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/shell/PdfFileChooser.java"));
        check(anchorMenuSrc.contains("pop.setWidth(effCardW + shadowPadPx * 2)")
                && anchorMenuSrc.contains("ThemeAnchorBounds.isAnchorWindowUsable(anchor)")
                && anchorMenuSrc.contains("ThemeAnchorBounds.attachLifecycleGuards(pop, anchor)")
                && anchorBoundsSrc.contains("getWindowToken() == null")
                && anchorBoundsSrc.contains("getWindowVisibleDisplayFrame(")
                && anchorBoundsSrc.contains("OnAttachStateChangeListener")
                && anchorBoundsSrc.contains("OnLayoutChangeListener"),
            "ThemeAnchorMenu/Bounds enforce window-token guard, visible frame clamping, width resize, and self-cleaning listeners");
        check(popoverSrc.contains("if (!shown[0]) holder.dismiss();")
                && fileDialogsSrc.contains("WindowManager.BadTokenException"),
            "Popover failed-show rollback and BadTokenException protection wired cleanly");
        check(browserHelperSrc.contains("if (!showAction.getAsBoolean()) openPopups.remove(pop);")
                && browserHelperSrc.contains("void dismissPopups()")
                && browserPanelSrc.contains("dialogs.dismissPopups()"),
            "BrowserWebViewHelper removes failed popups and BrowserToolPanel dismisses popups on panel hide");
        check(controlsSrc.contains("OnWindowFocusChangeListener")
                && controlsSrc.contains("setFocusableInTouchMode(false)")
                && compactSrc.contains("closeBtn.setFocusableInTouchMode(false)")
                && compactSrc.contains("isSubmittableInput("),
            "Auto-keyboard waits for window focus and ThemeCompactDialog blocks blank IME submit");
        check(browserChromeSrc.contains("final boolean[] settled = { false };")
                && drawerCtrlSrc.contains("final boolean[] settled = { false };")
                && pdfSrc.contains("final boolean[] settled = { false };"),
            "One-shot settled double-tap guards wired in BrowserPaneChrome, NativeDrawerController, and PdfFileChooser");
        check(previewCtrlSrc.contains("if (ToolWebPane.isWebViewInitialized())"),
            "BrowserPreviewController guards WebStorage.deleteOrigin behind ToolWebPane.isWebViewInitialized()");
    }

    private static void testFormalHardeningCe1ToCe14() throws Exception {
        // CE-1: split-screen narrow window clamps popup width & keeps right edge inside visible bounds
        ThemeAnchorBounds.VisibleBounds splitWin = new ThemeAnchorBounds.VisibleBounds(0, 0, 480, 1200);
        int effSplitW = ThemeAnchorBounds.clampCardWidth(600, splitWin, 24);
        check(effSplitW == 432, "CE-1: split-screen clamps 600px card to 432px");
        ThemeAnchorMenu.AnchorPos splitPos = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            300, 200, 80, 48, effSplitW, 300, splitWin, 24, 8);
        check(splitPos.x() >= 24 && splitPos.x() + effSplitW <= 480 - 24,
            "CE-1: split-screen popup stays strictly inside horizontal margins");

        // CE-2a: belowY < safeTop + tall popup clamps height & stays strictly within vertical safe rect
        ThemeAnchorBounds.VisibleBounds shortWin = new ThemeAnchorBounds.VisibleBounds(0, 0, 400, 200);
        int effShortH = ThemeAnchorBounds.clampCardHeight(180, shortWin, 24);
        check(effShortH == 152, "CE-2a: tall popup height clamps to safe vertical span 152px");
        ThemeAnchorMenu.AnchorPos ce2a = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            40, -50, 80, 20, 200, effShortH, shortWin, 24, 8);
        check(ce2a.y() == 24 && ce2a.y() + effShortH <= 200 - 24,
            "CE-2a: negative-belowY clamped popup fits strictly in [24, 176]");

        // CE-2b (Lean omega discovery): off-screen bottom anchor must NEVER place popup off-screen
        ThemeAnchorBounds.VisibleBounds normWin = new ThemeAnchorBounds.VisibleBounds(0, 0, 400, 800);
        ThemeAnchorMenu.AnchorPos ce2b = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            40, 950, 80, 48, 200, 100, normWin, 24, 8);
        check(ce2b.y() >= 24 && ce2b.y() + 100 <= 800 - 24 && ce2b.y() == 676,
            "CE-2b: off-screen bottom anchor (y=950) clamps inside [24, 776], got y=" + ce2b.y());
        ThemeAnchorMenu.AnchorPos extremeBottom = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            40, 5000, 80, 48, 200, 100, normWin, 24, 8);
        check(extremeBottom.y() >= 24 && extremeBottom.y() + 100 <= 800 - 24,
            "CE-2b: extreme bottom anchor clamps inside safe rect");
        ThemeAnchorMenu.AnchorPos extremeTop = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            40, -5000, 80, 48, 200, 100, normWin, 24, 8);
        check(extremeTop.y() >= 24 && extremeTop.y() + 100 <= 800 - 24,
            "CE-2b: extreme top anchor clamps inside safe rect");

        // CE-3: IME inset under SOFT_INPUT_ADJUST_NOTHING + exact RTL horizontal symmetry
        ThemeAnchorBounds.VisibleBounds fullFrame = ThemeAnchorBounds.resolveVisibleBounds(0, 0, 1080, 2400, 0, 0, 1080, 2400);
        ThemeAnchorBounds.VisibleBounds imeSafe = ThemeAnchorBounds.intersectInsets(fullFrame, 0, 0, 0, 900, 1080, 2400);
        check(imeSafe.bottom() == 1500, "CE-3: WindowInsets IME shrinks safe bottom to 1500 under ADJUST_NOTHING");
        ThemeAnchorBounds.VisibleBounds noDoubleSub = ThemeAnchorBounds.intersectInsets(imeSafe, 0, 0, 0, 900, 1080, 2400);
        check(noDoubleSub.bottom() == 1500, "CE-3: intersectInsets does not double-subtract IME inset");
        ThemeAnchorMenu.AnchorPos ce3 = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            100, 1350, 80, 80, 300, 300, imeSafe, 24, 8);
        check(ce3.flippedAbove() && ce3.y() == 1042 && ce3.y() + 300 <= 1500 - 24,
            "CE-3: popup flips above active IME without occlusion");

        ThemeAnchorBounds.VisibleBounds rtlBounds = new ThemeAnchorBounds.VisibleBounds(40, 80, 1040, 1600);
        int safeL = 40 + 24, safeR = 1040 - 24;
        for (int[] tc : new int[][] { { 200, 80, 300 }, { 400, 80, 300 }, { 920, 80, 300 }, { 100, 500, 300 }, { 320, 400, 300 } }) {
            int anchorL = tc[0], anchorW = tc[1], popW = tc[2];
            int mirroredL = safeL + safeR - (anchorL + anchorW);
            ThemeAnchorMenu.AnchorPos ltr = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
                anchorL, 300, anchorW, 60, popW, 200, rtlBounds, 24, 8, false);
            ThemeAnchorMenu.AnchorPos rtl = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
                mirroredL, 300, anchorW, 60, popW, 200, rtlBounds, 24, 8, true);
            check(ltr.x() + rtl.x() + popW == safeL + safeR,
                "CE-3 RTL symmetry holds for anchorL=" + anchorL + ", anchorW=" + anchorW);
        }

        // CE-4: shadowPad subtraction never produces negative window X/Y
        check(ThemeAnchorBounds.computeWindowOffset(8, 18) == 0, "CE-4: window offset clamps 8 - 18 to 0");
        check(ThemeAnchorBounds.computeWindowOffset(0, 18) == 0, "CE-4: window offset clamps 0 - 18 to 0");
        check(ThemeAnchorBounds.computeWindowOffset(30, 18) == 12, "CE-4: window offset preserves positive 30 - 18 = 12");

        // CE-5: ThemeCompactDialog recomputes card width dynamically on rotation / split-screen
        check(ThemeCompactDialog.computeCardWidthPx(2400, 2.5f, 420) == 1050, "CE-5: landscape tablet width 1050");
        int rotatedW = ThemeCompactDialog.computeCardWidthPx(1080, 2.5f, 420);
        check(rotatedW == 1000 && rotatedW <= 1080 - 80, "CE-5: rotated portrait width clamps to 1000 <= 1080 - 32dp");
        int splitCardW = ThemeCompactDialog.computeCardWidthPx(480, 2.5f, 420);
        check(splitCardW == 400 && splitCardW <= 480 - 80, "CE-5: split-screen compact width clamps to 400");
        String compactSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/ThemeCompactDialog.java"));
        check(compactSrc.contains("new FrameLayout.LayoutParams(WC, WC, Gravity.CENTER)")
                && compactSrc.contains("onConfigurationChanged(")
                && compactSrc.contains("computeBoundedCardHeight("),
            "CE-5/CE-6: ThemeCompactDialog dynamically recomputes width & cap on measure/config change");

        // CE-6: BoundedCard total height strictly <= cap even when chromeH >= cap (footer never clipped)
        check(ThemeCompactDialog.computeBoundedCardHeight(180, 210, 50) == 180, "CE-6: chromeH > cap clamps total to cap");
        check(ThemeCompactDialog.computeBoundedCardHeight(180, 180, 50) == 180, "CE-6: chromeH == cap clamps total to cap");
        check(ThemeCompactDialog.computeBoundedCardHeight(400, 120, 90) == 210, "CE-6: fits naturally when chrome+body < cap");
        check(ThemeCompactDialog.computeBoundedCardHeight(400, 120, 900) == 400, "CE-6: tall body clamps total to cap");
        for (int cap : new int[] { 1, 80, 180, 400 }) {
            for (int ch : new int[] { 0, 100, 180, 250 }) {
                for (int bd : new int[] { 0, 20, 200, 800 }) {
                    int h = ThemeCompactDialog.computeBoundedCardHeight(cap, ch, bd);
                    check(h >= 0 && h <= cap, "CE-6 invariant: total height <= cap");
                }
            }
        }

        // CE-7: DrawerDialogs.showSessionMenu width clamp never overflows narrow screens
        check(DrawerDialogs.computeSessionMenuWidthPx(200, 1.0f) == 184, "CE-7: 200px narrow screen clamps to 184 <= 200");
        check(DrawerDialogs.computeSessionMenuWidthPx(1080, 2.0f) == 472, "CE-7: wide screen caps at 236dp");
        check(DrawerDialogs.computeSessionMenuWidthPx(300, 2.0f) == 268, "CE-7: 300px @ 2x clamps to 268 <= 300 - 32");
        check(DrawerDialogs.computeSessionMenuWidthPx(10, 2.0f) == 1, "CE-7: ultra-narrow screen stays >= 1");

        // CE-8 & CE-9: BrowserWebViewHelper.JsGate settles JsResult exactly once, before dismiss(), across all traces
        for (boolean isAlert : new boolean[] { false, true }) {
            for (boolean dismissThrows : new boolean[] { false, true }) {
                // CE-8: dismissAll teardown followed by async OnDismissListener -> cancelCount=1, confirmCount=0
                AtomicInteger cfm = new AtomicInteger(), cnl = new AtomicInteger(), removed = new AtomicInteger();
                BrowserWebViewHelper.JsGate gTear = new BrowserWebViewHelper.JsGate(isAlert,
                    cfm::incrementAndGet, cnl::incrementAndGet,
                    () -> { if (dismissThrows) throw new IllegalArgumentException("detached"); },
                    removed::incrementAndGet);
                gTear.dismissForTeardown();
                gTear.onDismissed();
                gTear.confirmAndDismiss();
                check(gTear.isSettled() && cnl.get() == 1 && cfm.get() == 0 && removed.get() == 1,
                    "CE-8: dismissAll + async onDismiss settles exactly once (isAlert=" + isAlert + ")");

                // CE-9: positive click with throwing dismiss() settles BEFORE dismiss(), zero deadlock
                AtomicInteger cfm2 = new AtomicInteger(), cnl2 = new AtomicInteger();
                boolean[] settledBeforeDismiss = { false };
                BrowserWebViewHelper.JsGate gPos = new BrowserWebViewHelper.JsGate(isAlert,
                    cfm2::incrementAndGet, cnl2::incrementAndGet,
                    () -> {
                        settledBeforeDismiss[0] = (cfm2.get() == 1);
                        if (dismissThrows) throw new IllegalArgumentException("detached");
                    }, null);
                gPos.confirmAndDismiss();
                gPos.onDismissed();
                gPos.dismissForTeardown();
                check(settledBeforeDismiss[0] && cfm2.get() == 1 && cnl2.get() == 0,
                    "CE-9: confirm settles BEFORE dismiss() even when dismiss throws (isAlert=" + isAlert + ")");

                // Exhaustive 3-event trace check across all {confirm, cancel, teardown, onDismiss}
                for (int a = 0; a < 4; a++) {
                    for (int b = 0; b < 4; b++) {
                        AtomicInteger fc = new AtomicInteger(), fx = new AtomicInteger();
                        BrowserWebViewHelper.JsGate g = new BrowserWebViewHelper.JsGate(isAlert,
                            fc::incrementAndGet, fx::incrementAndGet,
                            () -> { if (dismissThrows) throw new IllegalArgumentException("detached"); }, null);
                        fireJsGateEvent(g, a);
                        fireJsGateEvent(g, b);
                        g.onDismissed();
                        check(fc.get() + fx.get() == 1 && g.isSettled(),
                            "CE-8/9 trace invariant: total settlements == 1 for (" + a + "," + b + ")");
                    }
                }
            }
        }

        // CE-10: WorkspaceFileMenuPopover rolls back DialogHolder when showAt returns false or throws
        WorkspaceFileDialogs.DialogHolder popHolder = new WorkspaceFileDialogs.DialogHolder();
        Object failTok = new Object();
        AtomicInteger failActionHits = new AtomicInteger();
        Runnable guardedFail = popHolder.guardToken(failTok, failActionHits::incrementAndGet);
        boolean okFalse = WorkspaceFileMenuPopover.openPopoverWith(
            popHolder, failTok, () -> false, () -> false, () -> {}, cb -> {});
        guardedFail.run();
        check(!okFalse && !popHolder.isShowing() && !popHolder.isPopoverShowing()
                && !popHolder.isActiveToken(failTok) && failActionHits.get() == 0,
            "CE-10: showAt==false rolls back DialogHolder with zero zombie token");
        Object throwTok = new Object();
        boolean okThrow = WorkspaceFileMenuPopover.openPopoverWith(
            popHolder, throwTok, () -> { throw new IllegalStateException("bad token"); }, () -> false, () -> {}, cb -> {});
        check(!okThrow && !popHolder.isActiveToken(throwTok),
            "CE-10: throwing showAt rolls back DialogHolder cleanly");
        Object okTok = new Object();
        boolean[] popVisible = { false };
        boolean okTrue = WorkspaceFileMenuPopover.openPopoverWith(
            popHolder, okTok, () -> { popVisible[0] = true; return true; }, () -> popVisible[0],
            () -> popVisible[0] = false, cb -> {});
        check(okTrue && popHolder.isActiveToken(okTok) && popHolder.isPopoverShowing(),
            "CE-10: showAt==true tracks active popover token");
        popHolder.destroy();

        // CE-11: Cancel / Close immediately blocks queued Confirm via ThemeDialogControls.ActionGate
        ThemeDialogControls.ActionGate cancelFirst = new ThemeDialogControls.ActionGate();
        cancelFirst.cancel();
        check(cancelFirst.isSettled() && !cancelFirst.claim(),
            "CE-11: Cancel/Close immediately blocks subsequent Confirm claim");
        ThemeDialogControls.ActionGate confirmFirst = new ThemeDialogControls.ActionGate();
        check(confirmFirst.claim() && !confirmFirst.claim(),
            "CE-11: Confirm claim is strictly one-shot");

        // CE-12: ThemeAnchorMenu.build wraps action with built-in single-shot guard even when actionGuard == null
        ThemeDialogControls.ActionGate menuGate = new ThemeDialogControls.ActionGate();
        AtomicInteger item1Hits = new AtomicInteger(), item2Hits = new AtomicInteger();
        Runnable w1 = ThemeAnchorBounds.wrapMenuAction(null, item1Hits::incrementAndGet, menuGate, null);
        Runnable w2 = ThemeAnchorBounds.wrapMenuAction(null, item2Hits::incrementAndGet, menuGate, null);
        w1.run(); w1.run(); w2.run();
        check(item1Hits.get() == 1 && item2Hits.get() == 0,
            "CE-12: null actionGuard still enforces per-menu single-shot execution across double-tap & sibling item");
        ThemeDialogControls.ActionGate dismissedGate = new ThemeDialogControls.ActionGate();
        AtomicInteger lateHits = new AtomicInteger();
        Runnable wLate = ThemeAnchorBounds.wrapMenuAction(null, lateHits::incrementAndGet, dismissedGate, null);
        dismissedGate.cancel();
        wLate.run();
        check(lateHits.get() == 0, "CE-12: dismissed menu blocks late queued click");

        // CE-13 & CE-14: null-safe direct checks + real Activity/ContextWrapper/Dialog/PopupWindow stub execution
        check(!ThemeDialogControls.isContextUsable(null), "CE-14: null context is not usable");
        check(!ThemeDialogControls.safeShow(null, null), "CE-14: safeShow(null, null) returns false");
        ThemeDialogControls.safeDismiss((Dialog) null);
        ThemeDialogControls.safeDismiss((android.widget.PopupWindow) null);
        AtomicInteger headRuns = new AtomicInteger(), tailRuns = new AtomicInteger();
        ThemeDialogControls.safeRunAll(
            headRuns::incrementAndGet,
            () -> { throw new IllegalArgumentException("terminal dismiss detached"); },
            () -> { throw new IllegalStateException("pdf chooser detached"); },
            tailRuns::incrementAndGet
        );
        check(headRuns.get() == 1 && tailRuns.get() == 1,
            "CE-13: safeRunAll isolates throwing teardown steps and completes tail cleanup");
        testCe13AndCe14WithAndroidStubs();

        // Wiring checks across shell / archive / terminal / pdf
        String termSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/web/TerminalPane.java"));
        String pdfSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/shell/PdfFileChooser.java"));
        String shellSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/shell/NativeWorkspaceShell.java"));
        String archiveSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceArchivePanel.java"))
            + "\n" + Files.readString(Path.of("android/java/ha/chi/neo/ui/files/WorkspaceArchiveDialogs.java"));
        String drawerSrc = Files.readString(Path.of("android/java/ha/chi/neo/ui/drawer/DrawerDialogs.java"));
        check(termSrc.contains("ThemeDialogControls.safeDismiss(") && pdfSrc.contains("ThemeDialogControls.safeDismiss(")
                && shellSrc.contains("ThemeDialogControls.safeRunAll("),
            "CE-13: TerminalPane, PdfFileChooser, and NativeWorkspaceShell wire safeDismiss/safeRunAll");
        check(archiveSrc.contains("ThemeDialogControls.isContextUsable(ctx)")
                && archiveSrc.contains("WorkspaceFileMenuPopover.safeShowDialog(")
                && drawerSrc.contains("ThemeDialogControls.isContextUsable(ctx)")
                && pdfSrc.contains("ThemeDialogControls.isContextUsable(act)"),
            "CE-14: WorkspaceArchivePanel, DrawerDialogs, and PdfFileChooser guard show() with isContextUsable/safeShow");
    }

    private static void fireJsGateEvent(BrowserWebViewHelper.JsGate g, int code) {
        switch (code) {
            case 0 -> g.confirmAndDismiss();
            case 1 -> g.cancelAndDismiss();
            case 2 -> g.dismissForTeardown();
            default -> g.onDismissed();
        }
    }

    /** Compiles real minimal Android Activity/ContextWrapper/Dialog/PopupWindow stubs and executes CE-13/CE-14 bytecode. */
    private static void testCe13AndCe14WithAndroidStubs() throws Exception {
        Path tmp = Files.createTempDirectory("hachineo-ce13-14-stubs");
        try {
            Path src = tmp.resolve("src"), bin = tmp.resolve("bin");
            Files.createDirectories(src.resolve("android/app"));
            Files.createDirectories(src.resolve("android/content"));
            Files.createDirectories(src.resolve("android/view"));
            Files.createDirectories(src.resolve("android/widget"));
            Files.createDirectories(bin);
            Files.writeString(src.resolve("android/content/Context.java"),
                "package android.content; public class Context { public String getPackageName() { return \"test\"; } public android.content.res.Resources getResources() { return null; } }\n", StandardCharsets.UTF_8);
            Files.writeString(src.resolve("android/content/ContextWrapper.java"),
                "package android.content; public class ContextWrapper extends Context { private final Context base; public ContextWrapper(Context b) { base = b; } public Context getBaseContext() { return base; } }\n", StandardCharsets.UTF_8);
            Files.writeString(src.resolve("android/view/Window.java"),
                "package android.view; public class Window { public View getDecorView() { return null; } }\n", StandardCharsets.UTF_8);
            Files.writeString(src.resolve("android/app/Activity.java"),
                "package android.app; public class Activity extends android.content.ContextWrapper { public boolean finishing, destroyed; public Activity(boolean f, boolean d) { super(null); finishing = f; destroyed = d; } public boolean isFinishing() { return finishing; } public boolean isDestroyed() { return destroyed; } }\n", StandardCharsets.UTF_8);
            Files.writeString(src.resolve("android/app/Dialog.java"),
                "package android.app; public class Dialog { public final android.content.Context ctx; public boolean showing, throwShow, throwDismiss; public int showCalls, dismissCalls; public Dialog(android.content.Context c) { ctx = c; } public android.content.Context getContext() { return ctx; } public android.view.Window getWindow() { return null; } public void setOnShowListener(android.content.DialogInterface.OnShowListener l) {} public boolean isShowing() { return showing; } public void show() { showCalls++; if (throwShow) throw new IllegalStateException(\"BadTokenException\"); showing = true; } public void dismiss() { dismissCalls++; if (throwDismiss) throw new IllegalArgumentException(\"View not attached\"); showing = false; } }\n", StandardCharsets.UTF_8);
            Files.writeString(src.resolve("android/widget/PopupWindow.java"),
                "package android.widget; public class PopupWindow { public boolean showing, throwDismiss; public int dismissCalls; public boolean isShowing() { return showing; } public void dismiss() { dismissCalls++; if (throwDismiss) throw new IllegalArgumentException(\"Popup detached\"); showing = false; } }\n", StandardCharsets.UTF_8);

            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            check(jc != null, "JDK JavaCompiler available for CE-13/CE-14 stub verification");
            int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", bin.toString(),
                src.resolve("android/content/Context.java").toString(),
                src.resolve("android/content/ContextWrapper.java").toString(),
                src.resolve("android/view/Window.java").toString(),
                src.resolve("android/app/Activity.java").toString(),
                src.resolve("android/app/Dialog.java").toString(),
                src.resolve("android/widget/PopupWindow.java").toString());
            check(rc == 0, "CE-13/CE-14 stub compilation succeeds");

            URL appClasses = ThemeDialogControls.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader cl = new URLClassLoader(new URL[] { bin.toUri().toURL(), appClasses },
                    WorkspaceFileTreeTest.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && (name.equals("android.content.Context")
                                || name.equals("android.content.ContextWrapper")
                                || name.equals("android.view.Window")
                                || name.equals("android.app.Activity")
                                || name.equals("android.app.Dialog")
                                || name.equals("android.widget.PopupWindow")
                                || name.startsWith("ha.chi.neo.ui.theme.ThemeDialogControls")
                                || name.startsWith("ha.chi.neo.ui.theme.ThemeDialogHelper")
                                || name.startsWith("ha.chi.neo.ui.theme.ThemeAnchorBounds")
                                || name.startsWith("ha.chi.neo.ui.theme.UiOverlayAnim"))) {
                            try { c = findClass(name); } catch (ClassNotFoundException ignored) { /* 委托父类加载 */ }
                        }
                        if (c == null) c = super.loadClass(name, false);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
            }) {
                Class<?> ctxCls = cl.loadClass("android.content.Context");
                Class<?> cwCls = cl.loadClass("android.content.ContextWrapper");
                Class<?> actCls = cl.loadClass("android.app.Activity");
                Class<?> dlgCls = cl.loadClass("android.app.Dialog");
                Class<?> popCls = cl.loadClass("android.widget.PopupWindow");
                Class<?> ctrlCls = cl.loadClass("ha.chi.neo.ui.theme.ThemeDialogControls");

                Method isUsable = ctrlCls.getMethod("isContextUsable", ctxCls);
                Method safeShow = ctrlCls.getMethod("safeShow", dlgCls, ctxCls);
                Method safeDismissDlg = ctrlCls.getMethod("safeDismiss", dlgCls);
                Method safeDismissPop = ctrlCls.getMethod("safeDismiss", popCls);

                Object plainCtx = ctxCls.getConstructor().newInstance();
                Object aliveAct = actCls.getConstructor(boolean.class, boolean.class).newInstance(false, false);
                Object finishAct = actCls.getConstructor(boolean.class, boolean.class).newInstance(true, false);
                Object deadAct = actCls.getConstructor(boolean.class, boolean.class).newInstance(false, true);
                Object wrapAlive = cwCls.getConstructor(ctxCls).newInstance(cwCls.getConstructor(ctxCls).newInstance(aliveAct));
                Object wrapFinish = cwCls.getConstructor(ctxCls).newInstance(cwCls.getConstructor(ctxCls).newInstance(finishAct));
                Object wrapDead = cwCls.getConstructor(ctxCls).newInstance(cwCls.getConstructor(ctxCls).newInstance(deadAct));

                check((Boolean) isUsable.invoke(null, plainCtx), "CE-14: plain Context is usable");
                check((Boolean) isUsable.invoke(null, aliveAct), "CE-14: alive Activity is usable");
                check((Boolean) isUsable.invoke(null, wrapAlive), "CE-14: double-wrapped alive Activity is usable");
                check(!(Boolean) isUsable.invoke(null, finishAct), "CE-14: finishing Activity is rejected");
                check(!(Boolean) isUsable.invoke(null, deadAct), "CE-14: destroyed Activity is rejected");
                check(!(Boolean) isUsable.invoke(null, wrapFinish), "CE-14: wrapped finishing Activity is rejected");
                check(!(Boolean) isUsable.invoke(null, wrapDead), "CE-14: wrapped destroyed Activity is rejected");

                Object dlgFinish = dlgCls.getConstructor(ctxCls).newInstance(wrapFinish);
                check(!(Boolean) safeShow.invoke(null, dlgFinish, wrapFinish) && dlgCls.getField("showCalls").getInt(dlgFinish) == 0,
                    "CE-14: safeShow skips dialog.show() on wrapped finishing Activity");
                Object dlgDead = dlgCls.getConstructor(ctxCls).newInstance(deadAct);
                check(!(Boolean) safeShow.invoke(null, dlgDead, null) && dlgCls.getField("showCalls").getInt(dlgDead) == 0,
                    "CE-14: safeShow inspects dialog.getContext() when ctx==null and skips dead Activity");
                Object dlgThrowShow = dlgCls.getConstructor(ctxCls).newInstance(aliveAct);
                dlgCls.getField("throwShow").setBoolean(dlgThrowShow, true);
                check(!(Boolean) safeShow.invoke(null, dlgThrowShow, aliveAct),
                    "CE-14: safeShow catches BadTokenException/RuntimeException and returns false");
                Object dlgOk = dlgCls.getConstructor(ctxCls).newInstance(aliveAct);
                check((Boolean) safeShow.invoke(null, dlgOk, aliveAct) && dlgCls.getField("showCalls").getInt(dlgOk) == 1,
                    "CE-14: safeShow shows dialog cleanly on alive Activity");

                // CE-13: safeDismiss swallows IllegalArgumentException from detached Dialog and PopupWindow
                Object dlgThrowDismiss = dlgCls.getConstructor(ctxCls).newInstance(aliveAct);
                dlgCls.getField("showing").setBoolean(dlgThrowDismiss, true);
                dlgCls.getField("throwDismiss").setBoolean(dlgThrowDismiss, true);
                safeDismissDlg.invoke(null, dlgThrowDismiss);
                check(dlgCls.getField("dismissCalls").getInt(dlgThrowDismiss) == 1,
                    "CE-13: safeDismiss(Dialog) invokes dismiss and swallows IllegalArgumentException");

                Object popThrowDismiss = popCls.getConstructor().newInstance();
                popCls.getField("showing").setBoolean(popThrowDismiss, true);
                popCls.getField("throwDismiss").setBoolean(popThrowDismiss, true);
                safeDismissPop.invoke(null, popThrowDismiss);
                check(popCls.getField("dismissCalls").getInt(popThrowDismiss) == 1,
                    "CE-13: safeDismiss(PopupWindow) invokes dismiss and swallows IllegalArgumentException");
            }
        } finally {
            try (Stream<Path> walk = Files.walk(tmp)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { /* 临时目录清理忽略 */ }
                });
            }
        }
    }

    private static void testArea1OptimisticDeleteAndTransition() {
        // 1. 乐观删除 + 失败局部回滚：支持当前目录，不误恢复已删项
        WorkspaceFileTree t = new WorkspaceFileTree();
        t.reset(folder("/ws", dir("docs"), file("a.txt"), file("b.txt"), file("c.txt")));
        check(t.rows().size() == 4, "initial tree has 4 visible rows");

        List<WorkspaceFileTree.RemovedEntry> snap = t.removePaths(List.of("/ws/a.txt", "/ws/c.txt"));
        check(snap.size() == 2 && !t.hasVisiblePath("/ws/a.txt") && !t.hasVisiblePath("/ws/c.txt")
            && t.hasVisiblePath("/ws/b.txt") && t.hasVisiblePath("/ws/docs") && t.rows().size() == 2,
            "optimistic removePaths immediately hides deleted items");

        // 模拟部分失败：a.txt 删除成功，c.txt 删除失败 -> 只恢复 c.txt 到原位，绝不闪回 a.txt
        WorkspaceFilesController.Source partialFailSrc = new WorkspaceFilesController.Source() {
            @Override public WorkspaceFiles.Directory list(String path) { return null; }
            @Override public WorkspaceFiles.Document file(String path) { return null; }
            @Override public WorkspaceFiles.Document diff(String path) { return null; }
            @Override public void delete(String path) throws java.io.IOException {
                if ("/ws/c.txt".equals(path)) throw new java.io.IOException("EACCES");
            }
        };
        WorkspaceFileActionsHelper.BatchDeleteOutcome outcome = WorkspaceFileActionsHelper.executeDeletes(
            partialFailSrc, List.of("/ws/a.txt", "/ws/c.txt"));
        check(outcome.failedPaths().equals(List.of("/ws/c.txt")) && "EACCES".equals(outcome.firstError()),
            "executeDeletes records exact failed path and first error message");
        List<WorkspaceFileTree.RemovedEntry> toRestore = WorkspaceFileActionsHelper.selectFailedEntries(snap, outcome.failedPaths());
        check(toRestore.size() == 1 && t.restoreRemoved(toRestore),
            "selectFailedEntries isolates only failed entry and restoreRemoved reinserts it");
        check(t.hasVisiblePath("/ws/c.txt") && !t.hasVisiblePath("/ws/a.txt")
            && t.rows().size() == 3,
            "partial rollback restores only failed c.txt without resurrecting succeeded deletes");

        // 删除目录条目时同步从可见行中移除
        t.removePaths(List.of("/ws/docs"));
        check(!t.hasVisiblePath("/ws/docs"),
            "removing directory removes it from visible paths");

        // 2. DialogHolder.guardTransition：先执行二次弹窗过渡（不提前 dismiss），仅在未接管时收口旧窗
        WorkspaceFileDialogs.DialogHolder h = new WorkspaceFileDialogs.DialogHolder();
        Object tokMenu = new Object(), tokConfirm = new Object();
        FakeDialogHandle menuDlg = new FakeDialogHandle(true, false, false);
        FakeDialogHandle confirmDlg = new FakeDialogHandle(true, false, false);
        h.openHandle(menuDlg, tokMenu, true);
        boolean[] menuStillShowingWhenConfirmOpens = { false };
        Runnable transClick = h.guardTransition(tokMenu, () -> {
            menuStillShowingWhenConfirmOpens[0] = menuDlg.isShowing() && menuDlg.dismissCalls == 0;
            h.openHandle(confirmDlg, tokConfirm, true);
        });
        transClick.run();
        transClick.run(); // one-shot
        check(menuStillShowingWhenConfirmOpens[0] && confirmDlg.isShowing() && h.isActiveToken(tokConfirm)
            && menuDlg.dismissCalls == 1,
            "guardTransition keeps old menu alive until confirm dialog opens, eliminating inter-dialog white flash");

        // 若 action 未接管旧窗，guardTransition 自动兜底 dismiss 旧窗
        FakeDialogHandle orphanDlg = new FakeDialogHandle(true, false, false);
        Object tokOrphan = new Object();
        h.openHandle(orphanDlg, tokOrphan, true);
        h.guardTransition(tokOrphan, () -> {}).run();
        check(!orphanDlg.isShowing() && orphanDlg.dismissCalls == 1,
            "guardTransition dismisses old dialog if action did not take over holder");
    }

    public static void run() throws Exception {
        WorkspaceFileTree t = new WorkspaceFileTree();
        t.reset(folder("/repo", dir("src"), dir("link"), file("README.md")));
        check(t.rows().size() == 3 && t.hasVisiblePath("/repo/src") && t.findRow("/repo/README.md") != null,
            "reset populates flat directory rows and index");
        t.reset(folder("/next", dir("new")));
        check(t.rows().size() == 1 && t.rows().get(0).path().equals("/next/new") && !t.hasVisiblePath("/repo/src"),
            "switching work roots discards stale directory rows");
        t.cancelLoads();
        check(t.rows().size() == 1, "cancelLoads leaves current root rows intact");

        var entries = new ArrayList<WorkspaceFiles.Entry>();
        for (int i = 0; i < 2600; i++) entries.add(file("x" + i));
        t.reset(new WorkspaceFiles.Directory("/big", "/", entries, List.of(), false));
        check(t.rows().size() == 2500 && t.partial(), "very wide directories cap row count and tell the user");
        testR112DialogHolderLifecycleContracts();
        testStoragePermissionAndBreadcrumbs();
        testUnifiedNativeDialogStyleContracts();
        testAdaptivePhoneTabletMenuContracts();
        testFormalHardeningCe1ToCe14();
        testArea1OptimisticDeleteAndTransition();
        System.out.println("PASS WorkspaceFileTreeTest (" + passed + " assertions)");
    }

    public static void main(String[] args) throws Exception { run(); }
}

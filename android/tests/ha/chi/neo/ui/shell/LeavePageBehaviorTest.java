package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.net.NativeChatClient;
import ha.chi.neo.ui.pages.CenterPageView;
import ha.chi.neo.ui.theme.NativeTheme;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Tier-2 离页行为（leave-page / dirty-confirm / back-navigation）按域回归单测（R-152，自
 * {@code NativeGlueContractsTest} 完整拆出）。
 * 覆盖：{@link NativeCenterPageHost#closeThenCore}、{@link NativeWorkspaceTools#closeThenCore}、
 * {@link NativeWorkspaceTools#requiresDirtyConfirm}、{@link NativeCenterPageHost.LeaveGate}
 * 票据/页身份/ABA/销毁守卫、真实 {@link NativeWorkspaceController}/{@link NativeCenterPageHost}/
 * {@link NativeSurfaceCoordinator} 离页提交时机及 {@code onBackPressed()} 返回行为。
 */
public final class LeavePageBehaviorTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testCenterPageCloseThenCore();
        testWorkspaceToolsDirtyViewerCloseThen();
        testLeavePageGateInvariants();
        testRuntimeLeaveCommitTimingAndBackNavigation();
        testFilesBackBehavior();
        testR3CursorOutOfRangeAndAnchoredTurnAfterCount();
        System.out.println("PASS LeavePageBehaviorTest (" + passed + " assertions)");
    }

    private static void testCenterPageCloseThenCore() {
        List<String> pageTrace = new ArrayList<>();
        AtomicInteger pageConfirms = new AtomicInteger();
        AtomicInteger pageCloses = new AtomicInteger();
        AtomicInteger pageAfters = new AtomicInteger();

        // No active page -> after runs directly, 0 confirm prompts, 0 closes
        NativeCenterPageHost.closeThenCore(false,
            cb -> {
                pageConfirms.incrementAndGet();
                pageTrace.add("confirm");
            },
            () -> {
                pageCloses.incrementAndGet();
                pageTrace.add("close");
            },
            () -> {
                pageAfters.incrementAndGet();
                pageTrace.add("after");
            });
        check(pageConfirms.get() == 0 && pageCloses.get() == 0 && pageAfters.get() == 1
                && pageTrace.equals(List.of("after")),
            "R-44 NativeCenterPageHost: no active page runs after directly with 0 confirm prompts");

        // Active page with confirm -> cancel (callback NOT invoked) -> 0 closes, 0 after commits
        pageTrace.clear();
        pageConfirms.set(0);
        pageCloses.set(0);
        pageAfters.set(0);
        List<Runnable> pendingPageConfirm = new ArrayList<>();
        NativeCenterPageHost.closeThenCore(true,
            cb -> {
                pageConfirms.incrementAndGet();
                pageTrace.add("confirm");
                pendingPageConfirm.add(cb);
            },
            () -> {
                pageCloses.incrementAndGet();
                pageTrace.add("close");
            },
            () -> {
                pageAfters.incrementAndGet();
                pageTrace.add("after");
            });
        check(pageConfirms.get() == 1 && pageCloses.get() == 0 && pageAfters.get() == 0
                && pendingPageConfirm.size() == 1,
            "R-44 NativeCenterPageHost: cancel (uninvoked confirm) yields 0 closes and 0 after commits");

        // Approve -> closeImmediate runs BEFORE after, exactly once
        pendingPageConfirm.get(0).run();
        check(pageCloses.get() == 1 && pageAfters.get() == 1
                && pageTrace.equals(List.of("confirm", "close", "after")),
            "R-44 NativeCenterPageHost: approve runs closeImmediate before after, exactly once");

        // Double-tap / duplicate confirm invocation -> one-shot guard blocks double close & double after
        pendingPageConfirm.get(0).run();
        pendingPageConfirm.get(0).run();
        check(pageCloses.get() == 1 && pageAfters.get() == 1
                && pageTrace.equals(List.of("confirm", "close", "after")),
            "R-44 NativeCenterPageHost: duplicate confirm invocation causes no double close or double after");

        // Active page with null confirmLeave (clean page) -> closeImmediate before after directly
        pageTrace.clear();
        pageCloses.set(0);
        pageAfters.set(0);
        NativeCenterPageHost.closeThenCore(true, null,
            () -> {
                pageCloses.incrementAndGet();
                pageTrace.add("close");
            },
            () -> {
                pageAfters.incrementAndGet();
                pageTrace.add("after");
            });
        check(pageCloses.get() == 1 && pageAfters.get() == 1 && pageTrace.equals(List.of("close", "after")),
            "R-44 NativeCenterPageHost: clean active page closes then runs after");

        // Null closeImmediate / null after safety
        NativeCenterPageHost.closeThenCore(false, null, null, null);
        NativeCenterPageHost.closeThenCore(true, Runnable::run, null, null);
        passed++;
    }

    private static void testWorkspaceToolsDirtyViewerCloseThen() {
        // Dirty tool-switch predicate (#4)
        check(NativeWorkspaceTools.requiresDirtyConfirm(true, true, true),
            "#4 NativeWorkspaceTools requires dirty confirmation when switching away from dirty viewer");
        check(!NativeWorkspaceTools.requiresDirtyConfirm(true, false, true),
            "#4 non-viewer tool panel does not trigger viewer dirty confirmation");

        // NativeWorkspaceTools.closeThenCore behavioral contracts (cancel, approve, double-tap/re-entry, no-active)
        List<String> toolTrace = new ArrayList<>();
        AtomicInteger toolConfirms = new AtomicInteger();
        AtomicInteger toolCloses = new AtomicInteger();
        AtomicInteger toolAfters = new AtomicInteger();

        // No active tool -> after runs directly, 0 confirm prompts, 0 closes
        NativeWorkspaceTools.closeThenCore(false, false, false,
            cb -> {
                toolConfirms.incrementAndGet();
                toolTrace.add("confirm");
            },
            () -> {
                toolCloses.incrementAndGet();
                toolTrace.add("close");
            },
            () -> {
                toolAfters.incrementAndGet();
                toolTrace.add("after");
            });
        check(toolConfirms.get() == 0 && toolCloses.get() == 0 && toolAfters.get() == 1
                && toolTrace.equals(List.of("after")),
            "R-44 NativeWorkspaceTools: no active tool runs after directly with 0 confirm prompts");

        // Dirty viewer -> cancel (confirm callback NOT invoked) -> 0 closes, 0 after commits
        toolTrace.clear();
        toolConfirms.set(0);
        toolCloses.set(0);
        toolAfters.set(0);
        boolean[] toolActive = { true };
        List<Runnable> pendingToolConfirm = new ArrayList<>();
        NativeWorkspaceTools.closeThenCore(false, toolActive[0], true,
            cb -> {
                toolConfirms.incrementAndGet();
                toolTrace.add("confirm");
                pendingToolConfirm.add(() -> {
                    if (toolActive[0]) cb.run();
                });
            },
            () -> {
                if (!toolActive[0]) return;
                toolActive[0] = false;
                toolCloses.incrementAndGet();
                toolTrace.add("close");
            },
            () -> {
                toolAfters.incrementAndGet();
                toolTrace.add("after");
            });
        check(toolConfirms.get() == 1 && toolCloses.get() == 0 && toolAfters.get() == 0
                && toolActive[0] && pendingToolConfirm.size() == 1,
            "R-44 NativeWorkspaceTools: dirty viewer cancel yields 0 closes and 0 after commits");

        // Dirty viewer -> approve -> closeImmediate runs BEFORE after, flips active=false
        pendingToolConfirm.get(0).run();
        check(!toolActive[0] && toolCloses.get() == 1 && toolAfters.get() == 1
                && toolTrace.equals(List.of("confirm", "close", "after")),
            "R-44 NativeWorkspaceTools: dirty viewer approve runs closeImmediate before after, exactly once");

        // Duplicate confirm tap once active flipped false -> no double close, no double after
        pendingToolConfirm.get(0).run();
        check(toolCloses.get() == 1 && toolAfters.get() == 1
                && toolTrace.equals(List.of("confirm", "close", "after")),
            "R-44 NativeWorkspaceTools: duplicate confirm after active flips false causes no double close or after");

        // Subsequent closeThenCore after active flipped false -> 0 extra prompts, 0 extra closes, runs after directly
        NativeWorkspaceTools.closeThenCore(false, toolActive[0], false,
            cb -> {
                toolConfirms.incrementAndGet();
                toolTrace.add("confirm");
            },
            () -> {
                toolCloses.incrementAndGet();
                toolTrace.add("close");
            },
            () -> {
                toolAfters.incrementAndGet();
                toolTrace.add("after2");
            });
        check(toolConfirms.get() == 1 && toolCloses.get() == 1 && toolAfters.get() == 2
                && toolTrace.equals(List.of("confirm", "close", "after", "after2")),
            "R-44 NativeWorkspaceTools: follow-up closeThenCore once closed skips confirm and close");

        // RT-B03: NativeWorkspaceTools.closeThenCore state machine (clean, dirty, disposed)
        List<String> trace = new ArrayList<>();
        NativeWorkspaceTools.closeThenCore(false, false, false, cb -> trace.add("confirm"),
            () -> trace.add("close"), () -> trace.add("after"));
        check(trace.equals(List.of("after")), "RT-B03 clean/no-current runs afterClosed immediately");
        trace.clear();
        NativeWorkspaceTools.closeThenCore(false, true, false, cb -> trace.add("confirm"),
            () -> trace.add("close"), () -> trace.add("after"));
        check(trace.equals(List.of("close", "after")), "RT-B03 clean tool closes then runs afterClosed");
        trace.clear();
        List<Runnable> pendingConfirm = new ArrayList<>();
        NativeWorkspaceTools.closeThenCore(false, true, true, cb -> {
            trace.add("confirm");
            pendingConfirm.add(cb);
        }, () -> trace.add("close"), () -> trace.add("after"));
        check(trace.equals(List.of("confirm")) && pendingConfirm.size() == 1,
            "RT-B03 dirty viewer defers close and switch until confirm");
        pendingConfirm.get(0).run();
        check(trace.equals(List.of("confirm", "close", "after")),
            "RT-B03 dirty viewer discard closes then switches");
        trace.clear();
        NativeWorkspaceTools.closeThenCore(true, true, false, cb -> trace.add("confirm"),
            () -> trace.add("close"), () -> trace.add("after"));
        check(trace.isEmpty(), "RT-B03 disposed tools never runs callbacks");
    }

    private static void testLeavePageGateInvariants() {
        // 3a. LeaveGate: no active page -> immediate commit, 0 confirms, 0 closes
        NativeCenterPageHost.LeaveGate gate = new NativeCenterPageHost.LeaveGate();
        List<String> trace = new ArrayList<>();
        gate.runGuarded(null, cb -> {
            trace.add("confirm");
            return true;
        }, () -> trace.add("close"), () -> trace.add("after"));
        check(trace.equals(List.of("after")), "R-105 LeaveGate: no active page runs after directly");

        // 3b. Clean page (confirmLeave returns false) -> closes once before after
        Object pageA = new Object();
        Object pageB = new Object();
        gate.onPageActivated(pageA);
        trace.clear();
        gate.runGuarded(pageA, cb -> false,
            () -> {
                gate.onPageCleared();
                trace.add("close");
            },
            () -> trace.add("after"));
        check(trace.equals(List.of("close", "after")) && gate.activePage() == null,
            "R-105 LeaveGate: clean page closes once before after");

        // 3c. Sync-approving confirmLeave returning false OR true -> still commits ONCE
        gate.onPageActivated(pageA);
        trace.clear();
        gate.runGuarded(pageA, cb -> {
            cb.run();
            return false;
        }, () -> {
            gate.onPageCleared();
            trace.add("close");
        }, () -> trace.add("after"));
        check(trace.equals(List.of("close", "after")),
            "R-105 LeaveGate: sync-approve returning false runs close+after once");

        gate.onPageActivated(pageA);
        trace.clear();
        gate.runGuarded(pageA, cb -> {
            cb.run();
            return true;
        }, () -> {
            gate.onPageCleared();
            trace.add("close");
        }, () -> trace.add("after"));
        check(trace.equals(List.of("close", "after")),
            "R-105 LeaveGate: sync-approve returning true runs close+after once");

        // 3d. Reject/Cancel -> 0 writes, retry after cancel works cleanly (no sticky busy lock)
        gate.onPageActivated(pageA);
        trace.clear();
        List<Runnable> pending = new ArrayList<>();
        gate.runGuarded(pageA, cb -> {
            trace.add("confirm1");
            pending.add(cb);
            return true;
        }, () -> {
            gate.onPageCleared();
            trace.add("close1");
        }, () -> trace.add("after1"));
        check(trace.equals(List.of("confirm1")) && gate.activePage() == pageA,
            "R-105 LeaveGate: reject/cancel keeps page active with 0 closes and 0 commits");

        // Double-tap / superseding leave request (ticket 2 invalidates ticket 1)
        gate.runGuarded(pageA, cb -> {
            trace.add("confirm2");
            pending.add(cb);
            return true;
        }, () -> {
            gate.onPageCleared();
            trace.add("close2");
        }, () -> trace.add("after2"));
        // Stale ticket 1 fires late -> MUST be ignored
        pending.get(0).run();
        check(trace.equals(List.of("confirm1", "confirm2")) && gate.activePage() == pageA,
            "R-105 LeaveGate: stale ticket 1 ignored after superseding leave request");
        // Fresh ticket 2 approved + double-clicked -> commits ONCE
        pending.get(1).run();
        pending.get(1).run();
        check(trace.equals(List.of("confirm1", "confirm2", "close2", "after2")) && gate.activePage() == null,
            "R-105 LeaveGate: ticket 2 approves once and blocks duplicate tap");

        // 3e. Page switch (pageA -> pageB) & ABA (pageA -> pageB -> pageA) invalidate old callback
        gate.onPageActivated(pageA);
        trace.clear();
        pending.clear();
        gate.runGuarded(pageA, cb -> {
            pending.add(cb);
            return true;
        }, () -> trace.add("closeA"), () -> trace.add("afterA"));
        gate.onPageActivated(pageB);
        pending.get(0).run();
        check(trace.isEmpty() && gate.activePage() == pageB,
            "R-105 LeaveGate: page identity change invalidates stale confirm callback");
        gate.onPageActivated(pageA); // ABA back to same page instance
        pending.get(0).run();
        check(trace.isEmpty() && gate.activePage() == pageA,
            "R-105 LeaveGate: ABA return to same page still rejects stale ticket");

        // 3f. Page-to-page open (closeBeforeAfter == null): cancel keeps pageA, approve activates pageB once
        trace.clear();
        pending.clear();
        gate.runGuarded(pageA, cb -> {
            pending.add(cb);
            return true;
        }, null, () -> {
            gate.onPageActivated(pageB);
            trace.add("openB");
        });
        check(trace.isEmpty() && gate.activePage() == pageA,
            "R-105 LeaveGate: page-to-page cancel keeps pageA active");
        pending.get(0).run();
        pending.get(0).run();
        check(trace.equals(List.of("openB")) && gate.activePage() == pageB,
            "R-105 LeaveGate: page-to-page approve switches once and ignores duplicate");

        // 3g. Existing page guardLeave pattern (clears dirty before calling host closeThen) -> 1 prompt total
        gate.onPageActivated(pageA);
        boolean[] dirty = { true };
        AtomicInteger prompts = new AtomicInteger(0);
        trace.clear();
        Runnable pageInnerAction = () -> gate.runGuarded(pageA, cb -> {
            if (!dirty[0]) return false;
            prompts.incrementAndGet();
            return true;
        }, () -> {
            gate.onPageCleared();
            trace.add("close");
        }, () -> trace.add("commit"));
        // Simulate ProjectsPageView.guardLeave: inner dialog approves -> clears dirty -> invokes host action
        prompts.incrementAndGet();
        dirty[0] = false;
        pageInnerAction.run();
        check(prompts.get() == 1 && trace.equals(List.of("close", "commit")),
            "R-105 LeaveGate: existing page guardLeave triggers no second confirm dialog");

        // 3h. Late composer text read on insertDraft/openCmdPalette: cancel=0 reads, approve reads latest text
        gate.onPageActivated(pageA);
        String[] composerBuf = { "before" };
        pending.clear();
        gate.runGuarded(pageA, cb -> {
            pending.add(cb);
            return true;
        }, gate::onPageCleared,
            () -> composerBuf[0] = composerBuf[0].startsWith("/") ? composerBuf[0] : ("/" + composerBuf[0]));
        check("before".equals(composerBuf[0]), "R-105 LeaveGate: cancelled cmd palette does not mutate composer text");
        composerBuf[0] = "updated";
        pending.get(0).run();
        check("/updated".equals(composerBuf[0]),
            "R-105 LeaveGate: approved cmd palette reads post-approval composer text");

        // 3i. Destroy before confirm settles & destroy inside closeBeforeAfter -> 0 after commits
        gate.onPageActivated(pageA);
        trace.clear();
        pending.clear();
        gate.runGuarded(pageA, cb -> {
            pending.add(cb);
            return true;
        }, () -> trace.add("close"), () -> trace.add("after"));
        gate.onDestroyed();
        pending.get(0).run();
        gate.runGuarded(null, cb -> {
            trace.add("confirmAfterDestroy");
            return true;
        }, () -> trace.add("closeAfterDestroy"), () -> trace.add("afterDestroy"));
        check(trace.isEmpty(), "R-105 LeaveGate: destroy invalidates pending and future leave callbacks");

        NativeCenterPageHost.LeaveGate gateDestroyDuringClose = new NativeCenterPageHost.LeaveGate();
        gateDestroyDuringClose.onPageActivated(pageA);
        trace.clear();
        gateDestroyDuringClose.runGuarded(pageA, cb -> false,
            () -> {
                trace.add("close");
                gateDestroyDuringClose.onDestroyed();
            },
            () -> trace.add("afterShouldNotRun"));
        check(trace.equals(List.of("close")),
            "R-105 LeaveGate: destroy during closeBeforeAfter suppresses after commit");
    }

    private static void testRuntimeLeaveCommitTimingAndBackNavigation() {
        try {
            Field unsafeF = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            unsafeF.setAccessible(true);
            Object unsafe = unsafeF.get(null);
            Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

            // Real NativeWorkspaceController: all 4 user switches gate on closeCenterPageThen; cancel = zero writes
            NativeWorkspaceController ctrl = (NativeWorkspaceController) alloc.invoke(
                unsafe, NativeWorkspaceController.class);
            NativeSessionMetaSync fakeMeta = (NativeSessionMetaSync) alloc.invoke(
                unsafe, NativeSessionMetaSync.class);
            WorkspaceProjectBinding keptBinding = new WorkspaceProjectBinding();
            keptBinding.setActiveSessionCwdOverride("s-keep", "/keep-cwd");
            keptBinding.setDraftProject("p-keep", "/keep-draft", "Keep");
            Field metaBindingF = NativeSessionMetaSync.class.getDeclaredField("projectBinding");
            metaBindingF.setAccessible(true);
            metaBindingF.set(fakeMeta, keptBinding);
            Field ctrlMetaF = NativeWorkspaceController.class.getDeclaredField("metaSync");
            Field ctrlDestroyedF = NativeWorkspaceController.class.getDeclaredField("destroyed");
            Field curTasksF = NativeWorkspaceController.class.getDeclaredField("currentTasks");
            ctrlMetaF.setAccessible(true);
            ctrlDestroyedF.setAccessible(true);
            curTasksF.setAccessible(true);
            ctrlMetaF.set(ctrl, fakeMeta);
            ctrlDestroyedF.setBoolean(ctrl, false);
            List<LiveStatusModels.TaskItem> origTasks = List.of(
                new LiveStatusModels.TaskItem("t1", "Keep", "", "in_progress", List.of()));
            curTasksF.set(ctrl, origTasks);

            AtomicInteger workingDirWrites = new AtomicInteger(0);
            ctrl.setOnWorkingDirChanged(dir -> workingDirWrites.incrementAndGet());

            NativeCenterPageHost.LeaveGate ctrlGate = new NativeCenterPageHost.LeaveGate();
            Object dirtyProjPage = new Object();
            ctrlGate.onPageActivated(dirtyProjPage);
            List<Runnable> ctrlConfirms = new ArrayList<>();
            Consumer<Runnable> closePageThen = after -> ctrlGate.runGuarded(
                dirtyProjPage, cb -> {
                    ctrlConfirms.add(cb);
                    return true;
                }, ctrlGate::onPageCleared, after);

            ctrl.setSurfaceHooks(null, closePageThen, null, null, null, null);

            // Trigger all 4 user switch entry points while dirty center page holds confirmation pending
            ctrl.onSwitchToNewChat();
            ctrl.onSwitchToNewChat("p1", "/proj/1", "Proj 1");
            ctrl.onSwitchToSession(new SessionSummary("s-target", "T", 0L, 0L, false, 0, "/s-dir"), "");
            ctrl.onSwitchToBookmark(
                new DrawerModels.BookmarkItem("b1", "s-bm", "BM", "", 0L, 1, "assistant", "snip", 0L));

            check(ctrlConfirms.size() == 4
                    && "/keep-cwd".equals(keptBinding.activeSessionOverrideCwd())
                    && "p-keep".equals(keptBinding.draftProjectId())
                    && curTasksF.get(ctrl) == origTasks
                    && workingDirWrites.get() == 0,
                "R-105 NativeWorkspaceController: cancelled user switches produce zero state writes");

            // Stale ticket #1 (from first onSwitchToNewChat) must be ignored even when invoked
            ctrlConfirms.get(0).run();
            check("/keep-cwd".equals(keptBinding.activeSessionOverrideCwd())
                    && "p-keep".equals(keptBinding.draftProjectId())
                    && ctrlGate.activePage() == dirtyProjPage,
                "R-105 NativeWorkspaceController: stale switch ticket ignored");

            // Approving latest ticket after controller destroyed -> clean no-op
            ctrlDestroyedF.setBoolean(ctrl, true);
            ctrlConfirms.get(3).run();
            check("/keep-cwd".equals(keptBinding.activeSessionOverrideCwd())
                    && "p-keep".equals(keptBinding.draftProjectId()),
                "R-105 NativeWorkspaceController: approved switch after destroy performs zero writes");

            // Approving a fresh ticket while alive enters commitUserSwitch ONCE (duplicate tap is no-op)
            ctrlDestroyedF.setBoolean(ctrl, false);
            ctrlGate.onPageActivated(dirtyProjPage);
            ctrlConfirms.clear();
            ctrl.onSwitchToSession(new SessionSummary("s-live", "Live", 0L, 0L, false, 0, ""), "");
            check(ctrlConfirms.size() == 1, "R-105 NativeWorkspaceController: retry after cancel prompts cleanly");
            boolean enteredCommit = false;
            try {
                ctrlConfirms.get(0).run();
            } catch (NullPointerException expectedOnUnwiredDeps) {
                for (StackTraceElement ste : expectedOnUnwiredDeps.getStackTrace()) {
                    if ("ha.chi.neo.ui.shell.NativeWorkspaceController".equals(ste.getClassName())
                            && ste.getMethodName().contains("commitUserSwitch")) {
                        enteredCommit = true;
                        break;
                    }
                }
            }
            check(enteredCommit && ctrlGate.activePage() == null,
                "R-105 NativeWorkspaceController: approving ticket closes page and enters commitUserSwitch");
            // Duplicate tap on already-approved callback must NOT re-enter commitUserSwitch
            ctrlConfirms.get(0).run();

            // Server-side adoption (onSessionAdopted / onSessionSwitched) must NOT wait on closeCenterPageThen
            ctrlGate.onPageActivated(dirtyProjPage);
            ctrlConfirms.clear();
            boolean hitServerAdopt = false;
            try {
                ctrl.onSessionAdopted("s-adopted");
            } catch (NullPointerException expectedOnNullMetaSync) {
                for (StackTraceElement ste : expectedOnNullMetaSync.getStackTrace()) {
                    if ("ha.chi.neo.ui.shell.NativeWorkspaceController".equals(ste.getClassName())
                            && "onSessionSwitched".equals(ste.getMethodName())) {
                        hitServerAdopt = true;
                        break;
                    }
                }
            }
            check(hitServerAdopt && ctrlConfirms.isEmpty() && ctrlGate.activePage() == dirtyProjPage,
                "R-105 NativeWorkspaceController: server onSessionAdopted bypasses leave confirmation");

            // Real NativeCenterPageHost: close() / onBackPressed() / insertDraft / openCmdPalette / newChat
            NativeCenterPageHost host = (NativeCenterPageHost) alloc.invoke(unsafe, NativeCenterPageHost.class);
            NativeCenterPageHost.LeaveGate hostGate = new NativeCenterPageHost.LeaveGate();
            List<Runnable> hostConfirms = new ArrayList<>();
            AtomicBoolean pageConsumesBack = new AtomicBoolean(false);
            CenterPageView dirtyPage = new CenterPageView() {
                @Override public String pageId() { return "projects"; }
                @Override public android.view.View asView() { return null; }
                @Override public void applyTheme(NativeTheme t) {}
                @Override public boolean onBackPressed() { return pageConsumesBack.get(); }
                @Override public boolean confirmLeave(Runnable proceed) {
                    hostConfirms.add(proceed);
                    return true;
                }
            };
            hostGate.onPageActivated(dirtyPage);
            Field gateF = NativeCenterPageHost.class.getDeclaredField("leaveGate");
            Field activePageF = NativeCenterPageHost.class.getDeclaredField("activePage");
            Field activeIdF = NativeCenterPageHost.class.getDeclaredField("activePageId");
            Field coordHooksF = NativeCenterPageHost.class.getDeclaredField("coordHooks");
            Field hostCtrlF = NativeCenterPageHost.class.getDeclaredField("controller");
            gateF.setAccessible(true);
            activePageF.setAccessible(true);
            activeIdF.setAccessible(true);
            coordHooksF.setAccessible(true);
            hostCtrlF.setAccessible(true);
            gateF.set(host, hostGate);
            activePageF.set(host, dirtyPage);
            activeIdF.set(host, "projects");
            hostCtrlF.set(host, ctrl);
            Class<?> hooksIface = Class.forName("ha.chi.neo.ui.shell.NativeCenterPageHost$CoordinatorHooks");
            Object noopHooks = Proxy.newProxyInstance(
                hooksIface.getClassLoader(), new Class<?>[] { hooksIface }, (p, m, a) -> null);
            coordHooksF.set(host, noopHooks);

            boolean closedNow = host.close();
            check(!closedNow && hostConfirms.size() == 1 && activePageF.get(host) == dirtyPage,
                "R-105 NativeCenterPageHost.close() returns false while dirty confirmation is pending");

            // insertDraft & openCmdPalette must not touch composerView (null) on cancel
            host.insertDraft("/plan");
            host.openCmdPalette();
            check(hostConfirms.size() == 3 && activePageF.get(host) == dirtyPage,
                "R-105 NativeCenterPageHost: insertDraft & openCmdPalette wait for leave confirmation before reading composer");

            // openSession / openBookmark / newChat delegate to controller once without duplicate close or premature cwd write
            int beforeHostConfirms = hostConfirms.size();
            ctrlConfirms.clear();
            host.openSession("s-page", "");
            host.openBookmark(
                new DrawerModels.BookmarkItem("b2", "s-page-bm", "T", "", 0L, 1, "assistant", "s", 0L));
            host.newChat("p1", "/proj/1", "Proj 1");
            check(hostConfirms.size() == beforeHostConfirms
                    && ctrlConfirms.size() == 3 && workingDirWrites.get() == 0,
                "R-105 NativeCenterPageHost: openSession/openBookmark/newChat route through controller without duplicate close or premature cwd");

            // Back-navigation behavior on NativeCenterPageHost:
            // 1) Page consumes back internally -> handled without invoking confirmLeave
            pageConsumesBack.set(true);
            int confirmsBeforeInternalBack = hostConfirms.size();
            check(host.onBackPressed() && hostConfirms.size() == confirmsBeforeInternalBack
                    && activePageF.get(host) == dirtyPage,
                "R-152 NativeCenterPageHost.onBackPressed: page-handled back skips leave confirm");
            // 2) Page delegates back -> triggers confirmLeave, returns true, keeps dirtyPage open until approved
            pageConsumesBack.set(false);
            check(host.onBackPressed() && hostConfirms.size() == confirmsBeforeInternalBack + 1
                    && activePageF.get(host) == dirtyPage,
                "R-152 NativeCenterPageHost.onBackPressed: dirty page back triggers confirm and stays open until approved");
            // 3) No active page -> returns false
            activePageF.set(host, null);
            check(!host.onBackPressed(),
                "R-152 NativeCenterPageHost.onBackPressed: idle host returns false");

            // Real NativeSurfaceCoordinator: exposes closeCenterPageThen(Runnable) and retires void closeCenterPage()
            Method coordCloseThenM = NativeSurfaceCoordinator.class.getDeclaredMethod(
                "closeCenterPageThen", Runnable.class);
            check(coordCloseThenM != null, "R-105 NativeSurfaceCoordinator exposes closeCenterPageThen(Runnable)");
            boolean hasLegacyVoidClose = false;
            for (Method m : NativeSurfaceCoordinator.class.getDeclaredMethods()) {
                if ("closeCenterPage".equals(m.getName()) && m.getParameterCount() == 0) hasLegacyVoidClose = true;
            }
            check(!hasLegacyVoidClose, "R-105 NativeSurfaceCoordinator retired fire-and-forget closeCenterPage()");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("R-105/R-152 reflection contract setup failed: " + e, e);
        }
    }

    private static void testFilesBackBehavior() {
        WorkspaceGeometry.Limits limits = new WorkspaceGeometry.Limits(
            840, 1000, 1, 220, 360, 340, 260, 520);
        // Tablet wide screen with docked files panel open: Back must close files before center page / app exit
        WorkspaceGeometry.Plan tabletDocked = WorkspaceGeometry.plan(
            1200, List.of(), limits, true, Boolean.TRUE, 260, 320, false);
        check(tabletDocked.filesDocked() && !tabletDocked.filesOverlay() && tabletDocked.filesOpen(),
            "tabletDocked plan docks files without overlay");
        check(NativeWorkspaceShell.shouldHandleFilesBack(tabletDocked, false),
            "Back handles docked files panel on tablet even when hasFileOverlay=false");

        // Phone narrow screen with files overlay open: Back must handle overlay files
        WorkspaceGeometry.Plan phoneOverlay = WorkspaceGeometry.plan(
            400, List.of(), limits, false, Boolean.TRUE, 260, 320, false);
        check(phoneOverlay.filesOverlay() && !phoneOverlay.filesDocked(),
            "phoneOverlay plan uses overlay mode for files");
        check(NativeWorkspaceShell.shouldHandleFilesBack(phoneOverlay, true),
            "Back handles overlay files panel on narrow screen");

        // Tablet wide screen with files explicitly closed: Back must NOT intercept files
        WorkspaceGeometry.Plan tabletClosed = WorkspaceGeometry.plan(
            1200, List.of(), limits, true, Boolean.FALSE, 260, 320, false);
        check(!tabletClosed.filesDocked() && !tabletClosed.filesOverlay() && !tabletClosed.filesOpen(),
            "tabletClosed plan leaves files closed");
        check(!NativeWorkspaceShell.shouldHandleFilesBack(tabletClosed, false),
            "Back falls through when files panel is closed");

        // Null plan fallback respects hasFileOverlay
        check(!NativeWorkspaceShell.shouldHandleFilesBack(null, false),
            "null plan with no file overlay does not consume Back");
        check(NativeWorkspaceShell.shouldHandleFilesBack(null, true),
            "null plan with active file overlay consumes Back");

        // Rapid double-Back & immediate revealFiles before onMeasure: synchronous requestedFilesOpen wins over stale plan
        check(!NativeWorkspaceShell.shouldHandleFilesBack(tabletDocked, false, Boolean.FALSE),
            "rapid second Back with requestedFilesOpen=false does not swallow Back on stale tabletDocked plan");
        check(NativeWorkspaceShell.shouldHandleFilesBack(tabletClosed, false, Boolean.TRUE),
            "immediate Back after revealFiles with requestedFilesOpen=true closes Files even on stale tabletClosed plan");
        check(NativeWorkspaceShell.shouldHandleFilesBack(tabletDocked, false, null),
            "auto-docked tablet (requestedFilesOpen=null) still closes visible Files first");

        // Terminal temporarily covering docked files: once terminal closes, behind filesOpen stays true
        WorkspaceGeometry.Plan withTerm = WorkspaceGeometry.withTerminal(
            1200, List.of(), limits, true, Boolean.TRUE, 260, 320, false, 360);
        check(withTerm.files().width() == 0 && withTerm.filesOpen(),
            "withTerminal preserves behind filesOpen=true even while files Span is EMPTY");
        check(NativeWorkspaceShell.shouldHandleFilesBack(withTerm, false, null),
            "shouldHandleFilesBack detects filesOpen=true behind terminal plan");
    }

    private static void testR3CursorOutOfRangeAndAnchoredTurnAfterCount() {
        // R3-H03: HTTP 409 cursor_out_of_range 识别，触发安全重载恢复而不永久卡死
        check(NativeChatController.isNewerCursorOutOfRange(new NativeChatClient.PageResult(false, null, 409, "cursor_out_of_range")),
            "R3-H03: HTTP 409 PageResult identified as cursor out-of-range");
        check(!NativeChatController.isNewerCursorOutOfRange(new NativeChatClient.PageResult(false, null, 500, "err")),
            "R3-H03: HTTP 500 does not trigger cursor reset");
        check(!NativeChatController.isNewerCursorOutOfRange(new NativeChatClient.PageResult(true, null, 200, "")),
            "R3-H03: HTTP 200 ok result is not cursor out-of-range");
        check(!NativeChatController.isNewerCursorOutOfRange(null),
            "R3-H03: null PageResult is not cursor out-of-range");

        // R3-L02: 锚点分页窗口 (hasMoreNewer=true) 内缺少稳定 uuid 时必须返回 -1 拒删，防按窗口局部 after 错删真实尾部
        List<UiBlock> blocks = List.of(
            new MsgFooterBlock("u0:foot", "live:r1:u0", "user", "", "Q1", false),
            new MsgFooterBlock("a0:foot", "live:r1:a0", "assistant", "", "A1", false),
            new MsgFooterBlock("u1:foot", "u:11111111-1111-4111-8111-000000000001", "user", "", "Q2", false)
        );
        check(NativeWorkspaceSessionOps.resolveTurnAfterCount(blocks, 0, "", true) == -1,
            "R3-L02: missing uuid inside anchored window (hasMoreNewer=true) fails closed with -1");
        check(NativeWorkspaceSessionOps.resolveTurnAfterCount(blocks, 0, "", false) == 1,
            "R3-L02: missing uuid at live tail (hasMoreNewer=false) counts remaining user turns accurately");
        check(NativeWorkspaceSessionOps.resolveTurnAfterCount(blocks, 0, "11111111-1111-4111-8111-000000000001", true) == 1,
            "R3-L02: stable uuid inside anchored window stays allowed");
    }
}

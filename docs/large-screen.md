# Large-screen & foldable layout

**English** · [简体中文](large-screen.zh-CN.md)

HachiNeo's P4 workspace (`NativeWorkspaceShell`) is built with pure Android views and adapts continuously to the **window width** (rather than screen orientation — a phone in landscape is wide and short, an unfolded foldable is nearly square, and split-screen gives half a display).

## Responsive columns

`WorkspaceColumns` delegates every measurement pass to the pure-JVM geometry solver `WorkspaceGeometry`, using the breakpoints defined in `WorkspaceGeometry.Limits`:

| Window width (dp) | Layout | Behavior |
|---|---|---|
| `< 840` | **Single column** | Center chat (or docked center page) fills the window. The left session drawer opens as a modal slide-over (`NativeWorkspaceDrawerHost`, with `21 dp` outer rounded corners on standard skins / `16 dp` on Shise, interactive horizontal swipe-to-open/close via `OverlayDrawerSwipeHelper`, and a smooth scrim backdrop). Opening the file tree, terminal, or a right-side tool panel covers the chat as a modal overlay and hides the soft keyboard automatically. |
| `≥ 840` (`dockAt`) | **Two columns** | Center chat pairs side by side with **either** the docked left session drawer **or** the docked right pane (file tree, terminal, or right tool panel). Opening the right pane on a two-column window automatically yields the left drawer slot so the chat retains its full reading width (the drawer remains reachable as an overlay via the top-bar button). |
| `≥ 1000` (`tripleAt`) | **Three columns** | Left session drawer + center chat (or center docked page below the native top bar) + right file tree (or terminal / tool panel) stay docked simultaneously, provided the window satisfies `minDrawer + minChat + minFiles + 2 × divider`. |
| Short landscape (`height < 500`, `width ≥ 720`, `width > height`) | **Compact drawer default** | When no saved drawer width exists, `ShellLayoutHelper.resolveInitialDrawerWidthDp` initializes the drawer to its compact minimum (`240 dp`) instead of the tablet default (`286 dp`) to preserve horizontal space. |

When a window narrows (entering split screen, rotating to portrait, or folding a device), docked panes transition smoothly into full-pane overlays while keeping session state, scroll positions, and open documents intact. Inside wide chat columns, `ShellLayoutHelper.horizontalReadingPadPx` centers message text within a comfortable reading measure, and `ShellLayoutHelper.dispatchSplitInsets` distributes status bar, navigation bar, and display cutout insets per column (with full RTL mirroring).

### Center docked pages & right-side panels

- **Left column**: native `SessionDrawerView` (sessions, search, bookmarks, trash, navigation pins, account menu).
- **Center column**: native `NativeChatView` + `ComposerView`, or one of the 9 docked center pages (`sessions`, `projects`, `sched`, `bookmarks`, `usage`, `caps`, `ext`, `help`, `changelog`) hosted inside `centerPageSlot` directly below the native top bar—leaving both the docked left drawer and right pane visible and interactive.
- **Right column**: native `WorkspaceFilesController` file tree, or an active right-side tool occupying the end slot (`TerminalPane`, `WorkspaceViewerPanel`, `WorkspaceGitPanel`, `WorkspaceArchivePanel`, `PdfToolboxPanel`, `DocumentToolPanel`, or `BrowserToolPanel`). Closing the tool restores the file tree without losing folder navigation or width preferences.

## Draggable splitters & width persistence

Both docked columns (`WorkspaceColumns`: `leftSplitter` and `rightSplitter`) and the narrow/phone overlay drawer (`NativeWorkspaceDrawerHost`: `overlaySplitter`) share the same native drag handle implementation (`WorkspaceSplitter`):

- **Touch & pointer ergonomics**: docked handles expose a `10 dp` hit area and the overlay drawer edge exposes a `16 dp` touch strip centered on the drawer's outer edge; dragging or focusing highlights the edge with the theme accent, API 24+ mice/trackpads show a horizontal double-arrow pointer cursor, RTL layouts mirror drag deltas automatically, and layout updates coalesce onto the display frame via `postOnAnimation`.
- **Width limits & persistence** (`ThemePrefs`, `ShellLayoutHelper`, `WorkspaceColumns` & `NativeWorkspaceDrawerHost`):
  - **Docked left drawer**: default `286 dp`, range `240–560 dp` (`drawer_w`).
  - **Overlay drawer (phones / narrow windows)**: default `286 dp`, range `200–560 dp` while reserving at least `40 dp` of scrim margin (`native_overlay_drawer_w`).
  - **Center chat**: protected minimum width `340 dp` (`minChat`).
  - **Right file tree**: default `340 dp`, range `280–680 dp` (`native_files_w`).
  - **Terminal & tool panes**: remember their widths independently (`native_terminal_w`, `native_tool_w`).
  - When both side panes compete for space, the side you dragged most recently takes width priority (`native_split_end`).
- **Reset to default**: double-tap (or click / keyboard-activate) any splitter to snap that pane back to its default width.

## Back-key / back-gesture priority

`NativeWorkspaceShell.onBackPressed()` resolves back navigation in deterministic priority order:

1. Full-window Settings overlay
2. Composer popovers (model picker, command/file suggestions, attachment menus)
3. Overlay session drawer (only when floating, never when docked)
4. Active right-side tool panel (`ToolPanel.back()`, then close)
5. Active terminal pane
6. Right-side file tree internal navigation history (when visible)
7. Modal file overlay (narrow windows)
8. Docked center page

Docked side columns are persistent workspace chrome rather than transient overlays, so pressing Back closes the focused task without unexpectedly collapsing your docked layout.

## Foldables

HachiNeo detects physical hinges and creases with zero external dependencies by reflecting on the system's vendor window extensions library (`androidx.window.extensions.WindowExtensionsProvider`) in [`Fold.java`](../android/java/ha/chi/neo/Fold.java) (supporting both vendor API level 1 `Activity` and level 2+ `Context` listeners). The manifest declares the extensions library as optional, so standard phones and tablets run unchanged.

`NativeHostBridge.attachFold()` forwards live window-space fold `Rect`s straight into `WorkspaceColumns`, which converts them into logical start/end `Span`s (accounting for RTL layout direction and IME bottom lift) and reserves at least a **4 dp** non-interactive gap across zero-width creases so no text or touch target lands on a hinge. `WorkspaceGeometry.folded()` then maps panes to physical leaves:

| Device posture | Layout |
|---|---|
| **Tri-fold** (2 vertical folds) | Left drawer, center chat, and right files/tools each occupy one physical panel; dividers lock onto the physical hinges (not draggable). |
| **Book-style foldable** (1 vertical fold, unfolded) | Docked drawer sits on the leading leaf and chat sits on the trailing leaf. Opening files, terminal, or a right tool steps the drawer aside so chat and the right pane each occupy a full leaf cleanly separated by the hinge. |
| **Horizontal fold** (tabletop / half-open) | `WorkspaceGeometry.tallestSegment()` confines the workspace to the tallest unobstructed vertical segment above or below the hinge, and `NativeWorkspaceShell`'s IME lift accounts for `spaceBelowChat()` so the keyboard never pushes content across the crease. |

- **Toggle**: **Settings → General** always exposes the foldable layout toggle (`cc_lay_fold`), allowing you to disable fold-aware layout and fall back to standard width breakpoints at any time.
- **Testing without foldable hardware**: on an Android emulator, inject synthetic folds with:

```sh
adb shell settings put global display_features "fold-[l,t,r,b]-flat"
```

Use `-half-opened` for half-open postures, and separate multiple creases with `;` to test tri-fold layouts. On AVDs with a hinge sensor, the virtual hinge angle overrides `display_features` after boot.

## Where the code lives

| File | Responsibility |
|---|---|
| [`NativeWorkspaceShell.java`](../android/java/ha/chi/neo/ui/shell/NativeWorkspaceShell.java) | Top-level P4 native workspace assembly, drawer/tool/surface coordination, IME lift, and back-stack priority |
| [`WorkspaceColumns.java`](../android/java/ha/chi/neo/ui/shell/WorkspaceColumns.java) | Custom `FrameLayout` placing drawer, chat, files, end tool/terminal, dividers, splitters, and live fold rects |
| [`WorkspaceGeometry.java`](../android/java/ha/chi/neo/ui/shell/WorkspaceGeometry.java) | Pure-JVM pixel-level solver for 1/2/3-column breakpoints, fold-aware leaf allocation, and width clamping |
| [`WorkspaceSplitter.java`](../android/java/ha/chi/neo/ui/shell/WorkspaceSplitter.java) | Reusable frame-coalesced drag handle (touch, mouse pointer icon, RTL mirroring, double-tap reset) |
| [`ShellLayoutHelper.java`](../android/java/ha/chi/neo/ui/shell/ShellLayoutHelper.java) | Initial compact landscape drawer sizing, reading-column padding, per-column system inset dispatch |
| [`Fold.java`](../android/java/ha/chi/neo/Fold.java) | Zero-dependency reflection bridge for `androidx.window.extensions` `WindowLayoutComponent` / `FoldingFeature` |

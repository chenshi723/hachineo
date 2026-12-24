package ha.chi.neo.ui.drawer;

/** Focused JVM regression: run main with DrawerAccountPopover compiled and android.jar on the classpath. */
public final class DrawerAccountPopoverParityGeometryTest {
    private static final int INSET = 8;
    private static final int GAP = 6;
    private static final int MIN_HEIGHT = 48;

    public static void main(String[] args) {
        var wide = DrawerAccountPopover.CardSpace.above(120, 40, 540, 120, 600, 420, 68, INSET, GAP);
        expect(404, wide.width(), "resized drawer follows footer width beyond the old cap");
        expect(128, wide.left(), "menu left inset in an offset task");
        expect(532, wide.right(), "menu right inset in an offset task");
        checkPlacement(wide, 270, 0, false);
        checkPlacement(wide, 270, 0, true);
        checkPlacement(wide, 270, 5, false);
        checkPlacement(wide, 270, 5, true);

        var clipped = DrawerAccountPopover.CardSpace.above(300, 100, 480, 290, 178, 240, 68, INSET, GAP);
        expect(164, clipped.width(), "narrow fold pane beats the old minimum width");
        expect(308, clipped.left(), "left edge clamps to the visible pane");
        expect(472, clipped.right(), "right edge clamps to the visible pane");
        expect(64, clipped.height(), "short pane caps the scrollable menu height");
        checkPlacement(clipped, clipped.height(), 5, false);
        checkPlacement(clipped, clipped.height(), 5, true);
        expect(clipped.top(), clipped.anchorBottom() + clipped.yOffset(clipped.height()),
            "maximum card height still clears the top inset");

        var noHeight = DrawerAccountPopover.CardSpace.above(300, 150, 480, 290, 178, 240, 68, INSET, GAP);
        if (noHeight.canShow(MIN_HEIGHT)) throw new AssertionError("menu must not overlap the footer or fold");
        var noWidth = DrawerAccountPopover.CardSpace.above(300, 100, 315, 290, 500, 240, 68, INSET, GAP);
        if (noWidth.canShow(MIN_HEIGHT)) throw new AssertionError("menu must not create a negative-width window");
        System.out.println("PASS DrawerAccountPopoverParityGeometryTest");
    }

    private static void checkPlacement(DrawerAccountPopover.CardSpace space, int height, int shadow, boolean rtl) {
        if (!space.canShow(MIN_HEIGHT)) throw new AssertionError("expected enough room for the menu");
        int windowLeft = space.anchorLeft() + space.xOffset(rtl, shadow);
        int windowTop = space.anchorBottom() + space.yOffset(height);
        expect(space.left(), windowLeft + (rtl ? shadow : 0), "face starts at the visual inset");
        expect(space.bottom(), windowTop + height, "face clears the footer by the visual gap");
        if (windowLeft < space.left() - INSET || windowLeft + space.width() + shadow > space.right() + INSET
                || windowTop < space.top() || windowTop + height + shadow > space.bottom() + GAP) {
            throw new AssertionError("popup or hard shadow left its allotted pane");
        }
    }

    private static void expect(int expected, int actual, String why) {
        if (expected != actual) throw new AssertionError(why + ": expected " + expected + ", got " + actual);
    }
}

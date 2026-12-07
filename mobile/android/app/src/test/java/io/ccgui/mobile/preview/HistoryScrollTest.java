package io.ccgui.mobile.preview;

final class HistoryScrollTest {
    public static void main(String[] args) {
        int top = HistoryScroll.offset(0, 0, 0, 1_800, 1_200, 1_800);
        int middle = HistoryScroll.offset(0, 0, 600, 1_800, 600, 1_800);
        int bottom = HistoryScroll.offset(0, 0, 1_200, 1_800, 0, 1_800);
        int travel = HistoryScroll.RANGE - HistoryScroll.EXTENT;
        if (top != 0 || middle != travel / 2 || bottom != travel) {
            throw new AssertionError("one tall row should reach both ends and move through the viewport");
        }
        int shortThenTall = HistoryScroll.offset(1, 10, 40, 80, 900, 1_000);
        int withinTall = HistoryScroll.offset(2, 10, 250, 1_000, 700, 1_000);
        int afterTall = HistoryScroll.offset(3, 8, 10, 40, 4, 50);
        if (!(0 < shortThenTall && shortThenTall < withinTall && withinTall < afterTall && afterTall < travel)) {
            throw new AssertionError("offset should move forward across rows with different heights");
        }
        System.out.println("HistoryScrollTest: long row and mixed-height rows passed");
    }
}

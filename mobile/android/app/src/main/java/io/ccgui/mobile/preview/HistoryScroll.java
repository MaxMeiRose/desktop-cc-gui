package io.ccgui.mobile.preview;

final class HistoryScroll {
    static final int RANGE = 10000;
    static final int EXTENT = 1800;

    private HistoryScroll() {}

    static int offset(int rowsAbove, int rowsBelow, int clippedTop, int firstHeight, int clippedBottom, int lastHeight) {
        double before = rowsAbove + fraction(clippedTop, firstHeight);
        double after = rowsBelow + fraction(clippedBottom, lastHeight);
        return before + after == 0 ? 0 : (int) Math.round((RANGE - EXTENT) * before / (before + after));
    }

    private static double fraction(int clipped, int height) {
        return height <= 0 ? 0 : Math.max(0, Math.min(1, (double) clipped / height));
    }
}

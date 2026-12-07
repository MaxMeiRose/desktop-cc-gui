package io.ccgui.mobile.preview;

final class HistoryEdge {
    private boolean watching;
    private boolean touching;
    private boolean scrolling;
    private boolean wasAway;
    private boolean used;
    private float startY;

    void begin(float positionY, boolean atTop) {
        watching = true;
        touching = true;
        used = false;
        wasAway = !atTop;
        startY = atTop ? positionY : Float.NaN;
    }

    void release() {
        touching = false;
        if (!scrolling) watching = false;
    }

    boolean scrollState(boolean moving, boolean atTop) {
        boolean load = !moving && arrive(atTop);
        scrolling = moving;
        if (!scrolling && !touching) watching = false;
        return load;
    }

    boolean arrive(boolean atTop) {
        if (!watching || used || !scrolling) return false;
        if (!atTop) {
            wasAway = true;
            return false;
        }
        if (!wasAway) return false;
        used = true;
        return true;
    }

    boolean approach(boolean near, boolean movingUp) {
        if (!near && watching) used = false;
        if (!near || !movingUp || !scrolling || !watching || used) return false;
        used = true;
        return true;
    }

    boolean pull(float positionY, boolean atTop, float threshold) {
        if (!touching || used || !atTop || Float.isNaN(startY) || positionY - startY < threshold) return false;
        used = true;
        return true;
    }

    void reset() {
        watching = false;
        touching = false;
        scrolling = false;
    }
}

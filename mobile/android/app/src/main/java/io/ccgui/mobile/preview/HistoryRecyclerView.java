package io.ccgui.mobile.preview;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.function.Consumer;

public final class HistoryRecyclerView extends RecyclerView {
    private Consumer<MotionEvent> touchObserver;

    public HistoryRecyclerView(Context context, AttributeSet attrs) { super(context, attrs); }

    void observeTouch(Consumer<MotionEvent> observer) { touchObserver = observer; }

    @Override public int computeVerticalScrollRange() { return HistoryScroll.RANGE; }

    @Override public int computeVerticalScrollExtent() {
        LinearLayoutManager layout = layout();
        return layout != null && (above(layout) || below(layout)) ? HistoryScroll.EXTENT : HistoryScroll.RANGE;
    }

    @Override public int computeVerticalScrollOffset() {
        LinearLayoutManager layout = layout();
        if (layout == null || !above(layout)) return 0;
        if (!below(layout)) return HistoryScroll.RANGE - HistoryScroll.EXTENT;
        int first = layout.findFirstVisibleItemPosition();
        int last = layout.findLastVisibleItemPosition();
        View top = layout.findViewByPosition(first);
        View bottom = layout.findViewByPosition(last);
        if (top == null || bottom == null) return 0;
        return HistoryScroll.offset(first, layout.getItemCount() - last - 1, getPaddingTop() - layout.getDecoratedTop(top),
                top.getHeight(), layout.getDecoratedBottom(bottom) - (getHeight() - getPaddingBottom()), bottom.getHeight());
    }

    private LinearLayoutManager layout() {
        return getLayoutManager() instanceof LinearLayoutManager ? (LinearLayoutManager) getLayoutManager() : null;
    }

    private boolean above(LinearLayoutManager layout) {
        int position = layout.findFirstVisibleItemPosition();
        View top = layout.findViewByPosition(position);
        return position > 0 || top != null && layout.getDecoratedTop(top) < getPaddingTop();
    }

    private boolean below(LinearLayoutManager layout) {
        int position = layout.findLastVisibleItemPosition();
        View bottom = layout.findViewByPosition(position);
        return position != NO_POSITION && (position < layout.getItemCount() - 1
                || bottom != null && layout.getDecoratedBottom(bottom) > getHeight() - getPaddingBottom());
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (touchObserver != null) touchObserver.accept(event);
        return super.dispatchTouchEvent(event);
    }
}

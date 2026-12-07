package io.ccgui.mobile.preview;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.method.LinkMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.node.Node;

final class ChatMarkdownView extends LinearLayout {
    private final TextView primary;
    private final int codeColor;
    private String source;

    ChatMarkdownView(Context context) {
        super(context);
        setOrientation(VERTICAL);
        codeColor = context.getColor(R.color.code_surface);
        primary = textView();
    }

    void setMarkdown(String markdown) {
        if (markdown.equals(source)) return;
        List<Integer> offsets = new ArrayList<>();
        if (source != null && markdown.startsWith(source)) {
            for (int index = 0; index < getChildCount(); index++) {
                View child = getChildAt(index);
                if (child instanceof HorizontalScrollView) offsets.add(child.getScrollX());
            }
        }
        source = markdown;
        List<ChatMarkdown.Block> blocks = ChatMarkdown.render(markdown, codeColor);
        if (blocks.size() == 1 && blocks.get(0).table == null && getChildCount() == 1 && getChildAt(0) == primary) {
            primary.setText(blocks.get(0).text);
            return;
        }
        removeAllViews();
        boolean firstText = true;
        int tableIndex = 0;
        for (ChatMarkdown.Block block : blocks) {
            if (block.table != null) {
                HorizontalScrollView table = tableView(block.table);
                LayoutParams placement = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                placement.topMargin = dp(3);
                placement.bottomMargin = dp(3);
                addView(table, placement);
                if (tableIndex < offsets.size()) {
                    int scroll = offsets.get(tableIndex);
                    if (scroll != 0) table.post(() -> table.scrollTo(scroll, 0));
                }
                tableIndex++;
            } else {
                TextView text = firstText ? primary : textView();
                firstText = false;
                text.setText(block.text);
                addView(text, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            }
        }
    }

    private TextView textView() {
        TextView text = new TextView(getContext());
        text.setTextSize(14);
        text.setTextColor(getContext().getColor(R.color.text_primary));
        text.setLinkTextColor(getContext().getColor(R.color.link));
        text.setLineSpacing(dp(2), 1f);
        text.setTextIsSelectable(true);
        text.setMovementMethod(LinkMovementMethod.getInstance());
        return text;
    }

    private HorizontalScrollView tableView(TableBlock block) {
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setHorizontalScrollBarEnabled(true);
        TableLayout table = new TableLayout(getContext());
        for (Node group = block.getFirstChild(); group != null; group = group.getNext()) {
            for (Node row = group.getFirstChild(); row != null; row = row.getNext()) {
                TableRow tableRow = new TableRow(getContext());
                tableRow.setBaselineAligned(false);
                for (Node item = row.getFirstChild(); item != null; item = item.getNext()) {
                    if (item instanceof TableCell) {
                        tableRow.addView(tableCell((TableCell) item), new TableRow.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
                    }
                }
                table.addView(tableRow, new TableLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            }
        }
        scroll.addView(table, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private TextView tableCell(TableCell cell) {
        TextView text = textView();
        text.setText(ChatMarkdown.renderCell(cell, codeColor));
        text.setTextSize(13);
        text.setMinWidth(dp(60));
        text.setMaxWidth(dp(220));
        text.setMinHeight(dp(30));
        text.setPadding(dp(8), dp(4), dp(8), dp(4));
        TableCell.Alignment alignment = cell.getAlignment();
        int horizontal = Gravity.START;
        if (alignment == TableCell.Alignment.CENTER) horizontal = Gravity.CENTER_HORIZONTAL;
        else if (alignment == TableCell.Alignment.RIGHT) horizontal = Gravity.END;
        text.setGravity(Gravity.CENTER_VERTICAL | horizontal);
        if (cell.isHeader()) text.setTypeface(text.getTypeface(), Typeface.BOLD);
        GradientDrawable outline = new GradientDrawable();
        outline.setColor(getContext().getColor(cell.isHeader() ? R.color.code_surface : R.color.surface));
        outline.setStroke(dp(1), getContext().getColor(R.color.border));
        text.setBackground(outline);
        return text;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}

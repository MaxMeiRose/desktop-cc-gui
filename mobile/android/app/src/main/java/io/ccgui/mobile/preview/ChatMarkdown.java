package io.ccgui.mobile.preview;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.View;

import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.BulletList;
import org.commonmark.node.Code;
import org.commonmark.node.CustomBlock;
import org.commonmark.node.Emphasis;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Heading;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.StrongEmphasis;
import org.commonmark.node.Text;
import org.commonmark.node.ThematicBreak;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class ChatMarkdown extends AbstractVisitor {
    private SpannableStringBuilder output = new SpannableStringBuilder();
    private final List<Block> blocks = new ArrayList<>();
    private final int codeColor;
    private int listDepth;
    private int itemNumber;
    private int nesting;
    private boolean tooDeep;

    private ChatMarkdown(int codeColor) {
        this.codeColor = codeColor;
    }

    static List<Block> render(String markdown, int codeColor) {
        ChatMarkdown renderer = new ChatMarkdown(codeColor);
        MarkdownContent.parse(markdown).accept(renderer);
        renderer.flushText();
        return renderer.tooDeep || renderer.blocks.isEmpty()
                ? Collections.singletonList(new Block(markdown, null)) : renderer.blocks;
    }

    static CharSequence renderCell(TableCell cell, int codeColor) {
        ChatMarkdown renderer = new ChatMarkdown(codeColor);
        cell.accept(renderer);
        return renderer.output;
    }

    @Override public void visit(CustomBlock node) {
        if (node instanceof TableBlock) {
            flushText();
            blocks.add(new Block(null, (TableBlock) node));
        } else super.visit(node);
    }

    private void flushText() {
        int end = output.length();
        while (end > 0 && output.charAt(end - 1) == '\n') end--;
        if (end == 0) return;
        output.delete(end, output.length());
        blocks.add(new Block(output, null));
        output = new SpannableStringBuilder();
    }

    static final class Block {
        final CharSequence text;
        final TableBlock table;

        Block(CharSequence text, TableBlock table) {
            this.text = text;
            this.table = table;
        }
    }

    @Override protected void visitChildren(Node node) {
        if (nesting >= 64) {
            tooDeep = true;
            return;
        }
        nesting++;
        super.visitChildren(node);
        nesting--;
    }

    @Override public void visit(Text node) { output.append(node.getLiteral()); }
    @Override public void visit(SoftLineBreak node) { output.append('\n'); }
    @Override public void visit(HardLineBreak node) { output.append('\n'); }
    @Override public void visit(HtmlInline node) { output.append(node.getLiteral()); }
    @Override public void visit(HtmlBlock node) { output.append(node.getLiteral()); paragraphEnd(); }
    @Override public void visit(ThematicBreak node) { output.append("────"); paragraphEnd(); }

    @Override public void visit(Paragraph node) {
        visitChildren(node);
        if (listDepth != 0) lineEnd();
        else paragraphEnd();
    }

    @Override public void visit(Heading node) {
        int start = output.length();
        visitChildren(node);
        addSpan(new StyleSpan(Typeface.BOLD), start);
        addSpan(new RelativeSizeSpan(node.getLevel() <= 2 ? 1.20f : 1.08f), start);
        paragraphEnd();
    }

    @Override public void visit(StrongEmphasis node) {
        int start = output.length();
        visitChildren(node);
        addSpan(new StyleSpan(Typeface.BOLD), start);
    }

    @Override public void visit(Emphasis node) {
        int start = output.length();
        visitChildren(node);
        addSpan(new StyleSpan(Typeface.ITALIC), start);
    }

    @Override public void visit(Code node) { code(node.getLiteral()); }
    @Override public void visit(FencedCodeBlock node) { code(node.getLiteral()); paragraphEnd(); }
    @Override public void visit(IndentedCodeBlock node) { code(node.getLiteral()); paragraphEnd(); }

    @Override public void visit(BlockQuote node) {
        int start = output.length();
        output.append("│ ");
        visitChildren(node);
        addSpan(new StyleSpan(Typeface.ITALIC), start);
    }

    @Override public void visit(OrderedList node) { list(node, node.getStartNumber()); }
    @Override public void visit(BulletList node) { list(node, -1); }

    @Override public void visit(ListItem node) {
        for (int depth = 1; depth < Math.min(listDepth, 8); depth++) output.append("  ");
        if (itemNumber < 0) output.append("• ");
        else output.append(Integer.toString(itemNumber++)).append(". ");
        visitChildren(node);
        lineEnd();
    }

    @Override public void visit(Link node) {
        int start = output.length();
        visitChildren(node);
        Uri destination = safeLink(node.getDestination());
        if (destination != null) {
            addSpan(new ClickableSpan() {
                @Override public void onClick(View widget) {
                    Intent intent = new Intent(Intent.ACTION_VIEW, destination).addCategory(Intent.CATEGORY_BROWSABLE);
                    try {
                        widget.getContext().startActivity(intent);
                    } catch (ActivityNotFoundException | SecurityException ignored) {
                    }
                }
            }, start);
        }
    }

    private void list(Node node, int start) {
        int parentNumber = itemNumber;
        itemNumber = start;
        listDepth++;
        visitChildren(node);
        listDepth--;
        itemNumber = parentNumber;
        if (listDepth == 0) paragraphEnd();
    }

    private void code(String literal) {
        int start = output.length();
        output.append(literal);
        addSpan(new TypefaceSpan("monospace"), start);
        addSpan(new BackgroundColorSpan(codeColor), start);
    }

    private void addSpan(Object span, int start) {
        if (output.length() > start) output.setSpan(span, start, output.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void lineEnd() {
        int length = output.length();
        if (length > 0 && output.charAt(length - 1) != '\n') output.append('\n');
    }

    private void paragraphEnd() {
        lineEnd();
        int length = output.length();
        if (length >= 2 && output.charAt(length - 2) != '\n') output.append('\n');
    }

    private static Uri safeLink(String raw) {
        try {
            URI url = URI.create(raw);
            if (url.getHost() != null && ("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))) {
                return Uri.parse(url.toASCIIString()).normalizeScheme();
            }
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }
}

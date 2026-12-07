package io.ccgui.mobile.preview;

import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.node.Code;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.Node;
import org.commonmark.node.StrongEmphasis;

final class MarkdownContentTest {
    private static int checks;

    public static void main(String[] args) {
        Node message = MarkdownContent.parse("先看 **结论**\n\n| 字段 | 值 |\n| :--- | ---: |\n| **状态** | `通过` |\n"
                + "| A\\|B | [详情](https://example.com) |\n\n继续说明");
        check(find(message, StrongEmphasis.class) != null, "bold text is recognized in a paragraph");
        TableBlock table = find(message, TableBlock.class);
        check(table != null, "table rows are parsed as one structured block");
        check(find(table, StrongEmphasis.class) != null && find(table, Code.class) != null,
                "table cells retain bold and inline code");
        TableCell header = find(table, TableCell.class);
        check(header.isHeader() && header.getAlignment() == TableCell.Alignment.LEFT
                && ((TableCell) header.getNext()).getAlignment() == TableCell.Alignment.RIGHT, "table headers and alignment remain available to native views");
        check(table.getLastChild().getLastChild().getFirstChild().getNext().getNext() == null
                && find(table, Link.class) != null, "escaped pipes preserve column count and links remain inline");
        Node code = MarkdownContent.parse("```markdown\n| 字段 | 值 |\n| --- | --- |\n| **状态** | 通过 |\n```");
        check(find(code, FencedCodeBlock.class) != null && find(code, TableBlock.class) == null && find(code, StrongEmphasis.class) == null,
                "code samples remain literal");
        String prefix = duplicate('例', Conversation.PREVIEW_CHARS - 6);
        Conversation.Line bold = new Conversation.Line(1, "assistant", prefix + " **结论**");
        check(find(MarkdownContent.parse(bold.markdownPreview(false)), StrongEmphasis.class) != null
                && find(MarkdownContent.parse(bold.markdownPreview(true)), StrongEmphasis.class) != null,
                "a nearby end keeps the full bold span in both previews");
        String paragraph = duplicate('a', 300) + "\n\n";
        String following = "| H | V |\n| --- | --- |\n| a | b |\n\n" + duplicate('b', 800);
        int boundary = MarkdownContent.pageEnd(paragraph + following, 0, (paragraph + following).length(), 320);
        check(boundary == paragraph.length() && find(MarkdownContent.parse((paragraph + following).substring(boundary)), TableBlock.class) != null,
                "a detail page ends before the table header instead of splitting it");
        System.out.println("MarkdownContent: " + checks + " checks passed");
    }

    private static String duplicate(char value, int count) {
        char[] text = new char[count];
        java.util.Arrays.fill(text, value);
        return new String(text);
    }

    private static <Type extends Node> Type find(Node node, Class<Type> type) {
        if (type.isInstance(node)) return type.cast(node);
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
            Type found = find(child, type);
            if (found != null) return found;
        }
        return null;
    }

    private static void check(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
        checks++;
    }
}

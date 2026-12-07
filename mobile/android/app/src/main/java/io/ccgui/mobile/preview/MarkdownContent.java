package io.ccgui.mobile.preview;

import java.util.Collections;

import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;

final class MarkdownContent {
    private static final int BOUNDARY_SLACK = 256;
    private static final Parser PARSER = Parser.builder().extensions(Collections.singletonList(TablesExtension.create())).build();

    private MarkdownContent() {}

    static Node parse(String markdown) { return PARSER.parse(markdown); }

    static int pageEnd(CharSequence text, int start, int length, int limit) {
        int end = Math.min(length, start + limit);
        if (length - end <= BOUNDARY_SLACK) return length;
        int earliest = start + limit / 2;
        int lineBreak = end;
        for (int index = end - 1; index > earliest; index--) {
            if (text.charAt(index) != '\n') continue;
            if (lineBreak == end) lineBreak = index + 1;
            int previous = index - 1;
            while (previous > earliest && (text.charAt(previous) == '\r' || text.charAt(previous) == ' '
                    || text.charAt(previous) == '\t')) previous--;
            if (text.charAt(previous) == '\n') return index + 1;
        }
        return lineBreak;
    }

    static int tailStart(CharSequence text, int length, int limit) {
        if (length - limit <= BOUNDARY_SLACK) return 0;
        int start = length - limit;
        int first = Math.max(1, start - BOUNDARY_SLACK);
        for (int index = start - 1; index >= first; index--) {
            if (text.charAt(index) == '\n' && text.charAt(index - 1) == '\n') return index + 1;
        }
        return start;
    }
}

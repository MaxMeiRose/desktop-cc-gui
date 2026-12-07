package io.ccgui.mobile.preview;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AssistantText {
    private static final String OPEN = "<oai-mem-citation>";
    private static final String CLOSE = "</oai-mem-citation>";
    private static final String ENTRIES = "<citation_entries>";
    private static final Pattern CITATION_TAIL = Pattern.compile(
            "<oai-mem-citation>\\s*<citation_entries>\\s*(.*?)</citation_entries>\\s*<rollout_ids>\\s*"
                    + "(?:[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\\s*)*"
                    + "</rollout_ids>\\s*</oai-mem-citation>\\s*", Pattern.DOTALL);
    private static final Pattern CITATION_ENTRY = Pattern.compile(":\\d+(?:-\\d+)?\\|note=\\[[^\\r\\n]*?\\]");

    private AssistantText() {}

    static int visibleEnd(CharSequence text, boolean streaming) {
        int end = text.length();
        int opening = lastIndex(text, OPEN);
        if (followsWhitespace(text, opening)) {
            int afterOpen = opening + OPEN.length();
            while (afterOpen < end && Character.isWhitespace(text.charAt(afterOpen))) afterOpen++;
            Matcher tail = CITATION_TAIL.matcher(text).region(opening, end);
            boolean complete = tail.matches() && CITATION_ENTRY.matcher(tail.group(1)).find();
            boolean pending = streaming && lastIndex(text, CLOSE) < opening && startsWithAvailable(text, afterOpen, ENTRIES);
            if ((complete || pending) && !isLiteral(text, opening)) return trimBefore(text, opening);
        }
        if (streaming) {
            int lastTag = lastIndex(text, "<");
            if (followsWhitespace(text, lastTag) && end - lastTag <= OPEN.length()
                    && startsWithAvailable(text, lastTag, OPEN) && !isLiteral(text, lastTag)) return trimBefore(text, lastTag);
        }
        return end;
    }

    private static int lastIndex(CharSequence text, String token) {
        return text instanceof StringBuilder ? ((StringBuilder) text).lastIndexOf(token) : text.toString().lastIndexOf(token);
    }

    private static boolean startsWithAvailable(CharSequence text, int start, String token) {
        int length = Math.min(token.length(), text.length() - start);
        for (int index = 0; index < length; index++) if (text.charAt(start + index) != token.charAt(index)) return false;
        return true;
    }

    private static boolean followsWhitespace(CharSequence text, int pos) {
        return pos >= 0 && (pos == 0 || Character.isWhitespace(text.charAt(pos - 1)));
    }

    private static int trimBefore(CharSequence text, int end) {
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) end--;
        return end;
    }

    private static boolean isLiteral(CharSequence text, int boundary) {
        char delimiter = 0;
        int fenceLength = 0;
        int inlineTicks = 0;
        boolean literalLine = false;
        for (int start = 0; start <= boundary;) {
            int end = start;
            while (end < boundary && text.charAt(end) != '\n') end++;
            int token = start;
            while (token < end && text.charAt(token) == ' ') token++;
            literalLine = token - start >= 4 || token < end && (text.charAt(token) == '\t' || text.charAt(token) == '>');
            boolean fenceLine = false;
            if (!literalLine && token < end && inlineTicks == 0) {
                char next = text.charAt(token);
                if (next == '`' || next == '~') {
                    int close = token;
                    while (close < end && text.charAt(close) == next) close++;
                    int count = close - token;
                    if (delimiter == 0 && count >= 3) {
                        delimiter = next;
                        fenceLength = count;
                        fenceLine = true;
                    } else if (delimiter == next && count >= fenceLength) {
                        while (close < end && Character.isWhitespace(text.charAt(close))) close++;
                        if (close == end) delimiter = 0;
                        fenceLine = true;
                    }
                }
            }
            if (!literalLine && !fenceLine && delimiter == 0) {
                for (int cursor = token; cursor < end;) {
                    if (text.charAt(cursor) != '`') {
                        cursor++;
                        continue;
                    }
                    int stop = cursor + 1;
                    while (stop < end && text.charAt(stop) == '`') stop++;
                    int count = stop - cursor;
                    if (inlineTicks == count) inlineTicks = 0;
                    else if (inlineTicks == 0 && (cursor == start || text.charAt(cursor - 1) != '\\')) inlineTicks = count;
                    cursor = stop;
                }
            }
            start = end + 1;
        }
        return delimiter != 0 || inlineTicks != 0 || literalLine;
    }
}

package io.ccgui.mobile.preview;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

final class ConversationTimeline {
    private final ArrayList<Row> rows = new ArrayList<>();
    private Conversation conversation;
    private Conversation.Run active;
    private int rawCount;

    boolean needsRebuild(Conversation current) {
        return conversation != current || (current != null && (rawCount != current.size() || active != current.active));
    }

    void rebuild(Conversation conversation) {
        this.conversation = conversation;
        active = conversation == null ? null : conversation.active;
        rows.clear();
        rawCount = conversation == null ? 0 : conversation.size();
        int replyStart = conversation != null && conversation.olderBefore == null ? 0 : -1;
        String replyTurn = null;
        Row lastReply = null;
        Row last = null;
        Conversation.Line previous = null;
        for (int index = 0; index < rawCount; index++) {
            Conversation.Line line = conversation.get(index);
            if (conversation.gapSeparates(previous, line)) {
                lastReply = null;
                replyStart = -1;
                last = null;
            }
            previous = line;
            boolean user = "user".equals(line.role);
            boolean assistant = "assistant".equals(line.role);
            if (user || (assistant && !Objects.equals(replyTurn, line.turnKey))) {
                if (lastReply != null) lastReply.replyStart = replyStart;
                lastReply = null;
                replyStart = user ? index + 1 : -1;
                replyTurn = line.turnKey;
            }
            if (line.observedBefore != null) last = mergeObserved(last, line.observedBefore);
            last = append(last, line, index);
            if (assistant && replyStart >= 0 && conversation.replyHistoryComplete(line) && !isActiveReply(line)
                    && line.hasVisibleText()) lastReply = last;
        }
        if (lastReply != null) lastReply.replyStart = replyStart;
    }

    boolean canCopy(Row row) {
        if (row == null || row.position >= rows.size() || rows.get(row.position) != row || row.isProcess()) return false;
        if (row.rawIndex < 0 || row.rawIndex >= conversation.size() || conversation.get(row.rawIndex) != row.line) return false;
        if ("user".equals(row.line.role)) return row.line.hasVisibleText();
        return row.replyStart >= 0 && !isActiveReply(row.line);
    }

    String copyText(Row row) {
        if (!canCopy(row)) return null;
        if ("user".equals(row.line.role)) return row.line.original();
        StringBuilder reply = new StringBuilder();
        for (int index = row.replyStart; index <= row.rawIndex; index++) {
            Conversation.Line line = conversation.get(index);
            if (!"assistant".equals(line.role) || !line.hasVisibleText()) continue;
            if (reply.length() > 0) reply.append("\n\n");
            reply.append(line.part(0, line.displayLength(false)));
        }
        return reply.toString();
    }

    private boolean isActiveReply(Conversation.Line line) {
        return conversation.active != null && conversation.active.turnKey.equals(line.turnKey);
    }

    private Row mergeObserved(Row last, List<Conversation.Line> observed) {
        Row saved = last != null && last.isProcess() ? last : null;
        List<Conversation.Line> canonical = saved == null ? Collections.emptyList() : saved.details;
        int originalCount = canonical.size();
        List<Conversation.Line> merged = Conversation.Line.mergeActivity(canonical, observed);
        if (saved != null) {
            for (Conversation.Line detail : canonical) saved.expanded |= detail.expanded;
        }
        for (int index = originalCount; index < merged.size(); index++) last = append(last, merged.get(index), -1);
        return last;
    }

    private Row append(Row last, Conversation.Line line, int rawIndex) {
        if (last != null && last.accepts(line)) {
            last.add(line);
            return last;
        }
        Row row = new Row(line, rows.size(), rawIndex);
        rows.add(row);
        return row;
    }

    int size() { return rows.size(); }

    Row get(int index) { return rows.get(index); }

    int indexOf(Conversation.Line anchor) {
        if (anchor == null) return -1;
        for (int index = 0; index < rows.size(); index++) {
            Row row = rows.get(index);
            if (sameLine(row.line, anchor)) return index;
            if (!row.isProcess()) continue;
            for (Conversation.Line detail : row.details) if (sameLine(detail, anchor)) return index;
        }
        return -1;
    }

    static boolean sameLine(Conversation.Line candidate, Conversation.Line anchor) {
        return candidate == anchor || anchor.seq >= 0 && candidate.seq == anchor.seq && candidate.role.equals(anchor.role);
    }

    static final class Row {
        final Conversation.Line line;
        final List<Conversation.Line> details;
        private final int position;
        private final int rawIndex;
        private int replyStart = -1;
        private String processRun;
        private boolean expanded;
        int toolCount;

        Row(Conversation.Line line, int position, int rawIndex) {
            this.line = line;
            this.position = position;
            this.rawIndex = rawIndex;
            details = line.isDetail() ? new ArrayList<>() : null;
            if (isProcess()) add(line);
        }

        boolean isProcess() { return details != null; }

        boolean expanded() { return expanded; }

        boolean accepts(Conversation.Line next) {
            return isProcess() && next.isDetail()
                    && (processRun == null || next.turnKey == null || processRun.equals(next.turnKey));
        }

        void add(Conversation.Line detail) {
            details.add(detail);
            if (detail.turnKey != null) processRun = detail.turnKey;
            if ("tool".equals(detail.role)) toolCount++;
            expanded |= detail.expanded;
        }

        void toggle() {
            if (!isProcess()) return;
            expanded = !expanded;
            for (Conversation.Line detail : details) detail.expanded = false;
            line.expanded = expanded;
        }

        long revision() {
            if (!isProcess()) return line.revision;
            long revision = details.size();
            if (expanded) for (Conversation.Line detail : details) revision += detail.revision;
            return revision;
        }
    }
}

package io.ccgui.mobile.preview;

import java.util.Arrays;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONObject;

final class ConversationCopyTest {
    private static final String CITATION_TAIL = "<oai-mem-citation>\n<citation_entries>\n"
            + "example.md:1-2|note=[private entry]\n</citation_entries>\n"
            + "<rollout_ids>\n01234567-89ab-cdef-0123-456789abcdef\n</rollout_ids>\n</oai-mem-citation>";

    public static void main(String[] args) {
        copiesOwnPromptAndOnlyLastVisibleAssistantRowInEachSavedTurn();
        waitsForLocalTurnToFinish();
        copiesObservedReplyWithMatchingPrompt();
        keepsUnmatchedLiveReplySeparateFromSavedHistory();
        waitsForEarlierPageToSupplyPrompt();
        rejectsRowsFromPreviousBuildsAndSessions();
        System.out.println("ConversationCopy: 6 scenarios passed");
    }

    private static void copiesOwnPromptAndOnlyLastVisibleAssistantRowInEachSavedTurn() {
        Conversation conversation = conversation("saved");
        String prompt = "  **First prompt** 🙂\n\n- Keep the spacing.\n";
        String firstSegment = "**First segment**";
        char[] padding = new char[Conversation.PREVIEW_CHARS];
        Arrays.fill(padding, 'x');
        String lastSegment = "```text\n  keep indentation\n```\n\n" + new String(padding) + "\n\nBeyond the preview 🙂";
        conversation.installPage(page(null,
                row(1, "user", prompt), row(2, "assistant", firstSegment),
                row(3, "thinking", "Private reasoning"), row(4, "tool", "lookup"),
                row(5, "tool_result", "Tool output"),
                row(6, "assistant", lastSegment + "\n\n" + CITATION_TAIL),
                row(7, "assistant", CITATION_TAIL),
                row(8, "user", "Second prompt"), row(9, "assistant", "Second answer")), null);

        ConversationTimeline timeline = timeline(conversation);
        expectSavedCopy(timeline, 1, prompt);
        expectSavedCopy(timeline, 2, null);
        expectSavedCopy(timeline, 6, firstSegment + "\n\n" + lastSegment);
        expectSavedCopy(timeline, 8, "Second prompt");
        expectSavedCopy(timeline, 9, "Second answer");
        expectCopyCount(timeline, 4, "saved turns");
    }

    private static void waitsForLocalTurnToFinish() {
        Conversation conversation = conversation("local");
        String prompt = "**Local prompt**";
        Conversation.Run run = conversation.begin("local-turn", prompt);
        conversation.snapshot(run, "First live segment");
        conversation.thinking(run, "Live reasoning");
        conversation.delta(run, "Last live segment ");
        conversation.delta(run, "🙂");

        ConversationTimeline timeline = timeline(conversation);
        expectCopy(timeline, timeline.get(0), prompt, "active turn prompt");
        expectCopyCount(timeline, 1, "active turn");
        check(!timeline.needsRebuild(conversation), "the active timeline reflects the current transcript");

        int beforeFinish = conversation.size();
        event(conversation, "local-turn", 1, "done", JSONObject.NULL);
        check(conversation.size() == beforeFinish && timeline.needsRebuild(conversation),
                "completion needs a rebuild even when the transcript size is unchanged");
        timeline.rebuild(conversation);
        expectCopy(timeline, timeline.get(1), null, "earlier live assistant row");
        expectCopy(timeline, timeline.get(timeline.size() - 1), "First live segment\n\nLast live segment 🙂",
                "completed live reply");
        expectCopy(timeline, timeline.get(0), prompt, "completed turn prompt");
        expectCopyCount(timeline, 2, "completed live turn");
    }

    private static void copiesObservedReplyWithMatchingPrompt() {
        Conversation conversation = conversation("observed");
        event(conversation, "observed-turn", 1, "local_task_prompt", "**Observed prompt**");
        event(conversation, "observed-turn", 2, "delta", "Observed reply");
        event(conversation, "observed-turn", 3, "done", JSONObject.NULL);

        ConversationTimeline timeline = timeline(conversation);
        expectCopy(timeline, timeline.get(0), "**Observed prompt**", "observed prompt");
        expectCopy(timeline, timeline.get(1), "Observed reply", "reply with a matching prompt event");
        expectCopyCount(timeline, 2, "observed turn");
    }

    private static void keepsUnmatchedLiveReplySeparateFromSavedHistory() {
        Conversation conversation = conversation("mixed");
        conversation.installPage(page(null, row(1, "user", "Saved prompt"), row(2, "assistant", "Saved reply")), null);
        event(conversation, "unmatched-turn", 1, "delta", "Unmatched live output");
        event(conversation, "unmatched-turn", 2, "done", JSONObject.NULL);

        ConversationTimeline timeline = timeline(conversation);
        expectSavedCopy(timeline, 1, "Saved prompt");
        expectSavedCopy(timeline, 2, "Saved reply");
        expectCopy(timeline, timeline.get(timeline.size() - 1), null, "completed live output without a prompt event");
        expectCopyCount(timeline, 2, "saved turn followed by unmatched output");
    }

    private static void waitsForEarlierPageToSupplyPrompt() {
        Conversation conversation = conversation("paged");
        conversation.installPage(page(12L, row(12, "assistant", "End of reply"),
                row(13, "user", "Later prompt"), row(14, "assistant", "Later reply")), null);

        ConversationTimeline timeline = timeline(conversation);
        expectSavedCopy(timeline, 12, null);
        expectSavedCopy(timeline, 14, "Later reply");

        conversation.installPage(page(8L, row(8, "user", "Earlier prompt"),
                row(9, "assistant", "Start of reply")), 12L);
        check(conversation.canReadEarlier(), "the prompt arrives while more history is still available");
        check(timeline.needsRebuild(conversation), "prepending history needs a rebuild");
        timeline.rebuild(conversation);
        expectSavedCopy(timeline, 8, "Earlier prompt");
        expectSavedCopy(timeline, 9, null);
        expectSavedCopy(timeline, 12, "Start of reply\n\nEnd of reply");
        expectSavedCopy(timeline, 14, "Later reply");
    }

    private static void rejectsRowsFromPreviousBuildsAndSessions() {
        JSONObject history = page(null, row(1, "user", "Prompt"), row(2, "assistant", "Reply"));
        Conversation first = conversation("first");
        first.installPage(history, null);
        ConversationTimeline timeline = timeline(first);
        ConversationTimeline.Row oldPrompt = timeline.get(0);
        ConversationTimeline.Row oldReply = timeline.get(1);
        expectCopy(timeline, oldPrompt, "Prompt", "original prompt row");
        expectCopy(timeline, oldReply, "Reply", "original reply row");

        timeline.rebuild(first);
        expectCopy(timeline, oldPrompt, null, "prompt from before rebuilding");
        expectCopy(timeline, oldReply, null, "reply from before rebuilding");
        ConversationTimeline.Row beforeSwitch = timeline.get(1);
        expectCopy(timeline, beforeSwitch, "Reply", "rebuilt reply row");

        Conversation second = conversation("second");
        second.installPage(history, null);
        check(timeline.needsRebuild(second), "switching sessions needs a rebuild even with identical history");
        timeline.rebuild(second);
        expectCopy(timeline, beforeSwitch, null, "reply row from the previous session");
        expectSavedCopy(timeline, 1, "Prompt");
        expectSavedCopy(timeline, 2, "Reply");
    }

    private static Conversation conversation(String sessionId) {
        return new Conversation("codex", "D:/test", sessionId, "Demo", null, null, null, null);
    }

    private static ConversationTimeline timeline(Conversation conversation) {
        ConversationTimeline timeline = new ConversationTimeline();
        timeline.rebuild(conversation);
        return timeline;
    }

    private static JSONObject page(Long cursor, JSONObject... rows) {
        JSONArray messages = new JSONArray();
        for (JSONObject row : rows) messages.put(row);
        return RemoteClient.object("messages", messages, "nextBefore", cursor);
    }

    private static JSONObject row(long seq, String role, String text) {
        return RemoteClient.object("seq", seq, "role", role, "text", text);
    }

    private static void event(Conversation conversation, String runId, long seq, String kind, Object data) {
        check(conversation.acceptEvent(RemoteClient.object("runId", runId, "engine", "codex",
                "sessionId", conversation.sessionId, "seq", seq, "kind", kind, "data", data)),
                "expected " + runId + " to accept " + kind);
    }

    private static void expectSavedCopy(ConversationTimeline timeline, long seq, String expected) {
        for (int index = 0; index < timeline.size(); index++) {
            ConversationTimeline.Row row = timeline.get(index);
            if (row.line.seq == seq) {
                expectCopy(timeline, row, expected, "saved row " + seq);
                return;
            }
        }
        throw new AssertionError("missing saved row " + seq);
    }

    private static void expectCopyCount(ConversationTimeline timeline, int expected, String scenario) {
        int actual = 0;
        for (int index = 0; index < timeline.size(); index++) {
            ConversationTimeline.Row row = timeline.get(index);
            if (timeline.canCopy(row)) actual++;
            else check(timeline.copyText(row) == null, scenario + ": ineligible row " + index + " returns no text");
        }
        check(actual == expected, scenario + ": expected " + expected + " copyable rows, got " + actual);
    }

    private static void expectCopy(ConversationTimeline timeline, ConversationTimeline.Row row, String expected,
                                   String scenario) {
        check(timeline.canCopy(row) == (expected != null), scenario + ": copy eligibility");
        check(Objects.equals(expected, timeline.copyText(row)), scenario + ": copied Markdown");
    }

    private static void check(boolean passed, String scenario) {
        if (!passed) throw new AssertionError(scenario);
    }
}

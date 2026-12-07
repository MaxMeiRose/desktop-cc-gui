package io.ccgui.mobile.preview;

import org.json.JSONObject;

final class ConversationEventsTest {
    public static void main(String[] args) {
        observesExternalStream("desktop-run", false);
        observesExternalStream("bot-run", true);
        rejectsEventsForOtherConversations();
        keepsLocalRunOwned();
        reportsRunPhaseFromEvents();
        System.out.println("ConversationEvents: 5 scenarios passed");
    }

    private static void observesExternalStream(String runId, boolean bot) {
        Conversation conversation = conversation("selected");
        check(conversation.acceptEvent(event(runId, "codex", "selected", 10, "delta", "First", bot)),
                runId + " starts streaming without a local send");
        Conversation.Run run = conversation.active;
        check(run != null && runId.equals(run.id) && !run.owned, runId + " cannot be interrupted locally");
        check(conversation.size() == 1 && "assistant".equals(conversation.get(0).role)
                && "First".equals(conversation.get(0).original()), runId + " shows its first delta");

        check(conversation.acceptEvent(event(runId, "codex", "selected", 11, "delta", " reply", bot)),
                runId + " accepts the next delta");
        check(!conversation.acceptEvent(event(runId, "codex", "selected", 11, "delta", " reply", bot)),
                runId + " ignores a duplicate sequence number");
        check(conversation.size() == 1 && "First reply".equals(conversation.get(0).original()),
                runId + " appends each delta once");
        check(conversation.acceptEvent(event(runId, "codex", "selected", 12, "done", JSONObject.NULL, bot))
                && conversation.active == null, runId + " clears the active run on completion");
    }

    private static void rejectsEventsForOtherConversations() {
        Conversation conversation = conversation("selected");
        check(!conversation.acceptEvent(event("other-engine", "claude", "selected", 10, "delta", "unrelated", false)),
                "a matching session ID from another engine does not start a run");
        check(!conversation.acceptEvent(event("other-session", "codex", "other", 10, "delta", "unrelated", false)),
                "an event from another session does not start a run");
        check(conversation.active == null && conversation.size() == 0, "unrelated events leave the transcript unchanged");
    }

    private static void keepsLocalRunOwned() {
        Conversation conversation = conversation(null);
        Conversation.Run run = conversation.begin("local-run", "Local prompt");
        check(run.owned, "begin marks a locally sent run as eligible for interruption");
        check(conversation.acceptEvent(event("local-run", "codex", null, 1, "delta", "Local reply", false)),
                "a local run accepts its own delta before a session ID is available");
        check(!conversation.acceptEvent(event("other-run", "codex", null, 2, "delta", "unrelated", false)),
                "another run cannot append to a local run");
        check(conversation.active == run && run.owned && conversation.size() == 2
                && "user".equals(conversation.get(0).role) && "Local prompt".equals(conversation.get(0).original())
                && "assistant".equals(conversation.get(1).role) && "Local reply".equals(conversation.get(1).original()),
                "the local prompt and reply stay on the owned run");
    }

    private static void reportsRunPhaseFromEvents() {
        Conversation conversation = conversation("selected");
        Conversation.Run run = conversation.begin("run", "Check this");
        check(conversation.phase() == Conversation.Phase.SENDING, "waiting for launch is distinct from streaming");
        conversation.acceptEvent(event("run", "codex", "selected", 1, "launch", RemoteClient.object(), false));
        check(conversation.phase() == Conversation.Phase.RUNNING, "a launch without text is running");
        conversation.acceptEvent(event("run", "codex", "selected", 2, "thinking", "Inspect", false));
        check(conversation.phase() == Conversation.Phase.RUNNING, "thinking does not count as assistant text streaming");
        conversation.acceptEvent(event("run", "codex", "selected", 3, "delta", "First words", false));
        check(conversation.phase() == Conversation.Phase.STREAMING, "only assistant deltas show streaming");
        run.verifying = true;
        check(conversation.phase() == Conversation.Phase.VERIFYING, "disconnection invalidates the running status");
        conversation.acceptEvent(event("run", "codex", "selected", 4, "usage", RemoteClient.object(), false));
        check(conversation.phase() == Conversation.Phase.RUNNING, "a status-only event after reconnect does not resume a past stream");
        conversation.acceptEvent(event("run", "codex", "selected", 5, "question", RemoteClient.object(), false));
        check(conversation.phase() == Conversation.Phase.DESKTOP_ACTION, "permission questions require desktop action");
        run.stopRequested = true;
        check(conversation.phase() == Conversation.Phase.STOPPING, "a queued stop is visible");
        conversation.acceptEvent(event("run", "codex", "selected", 6, "done", JSONObject.NULL, false));
        check(conversation.phase() == Conversation.Phase.FINISHED, "done ends the round");
        conversation.begin("next", "Again");
        conversation.acceptEvent(event("next", "codex", "selected", 1, "error", "Unavailable", false));
        check(conversation.phase() == Conversation.Phase.FAILED, "errors are distinct from normal completion");
    }

    private static Conversation conversation(String sessionId) {
        return new Conversation("codex", "D:/test", sessionId, "Demo", null, null, null, null);
    }

    private static JSONObject event(String runId, String engine, String sessionId, long seq, String kind, Object data,
                                    boolean bot) {
        return RemoteClient.object("runId", runId, "engine", engine, "sessionId", sessionId,
                "seq", seq, "kind", kind, "data", data, "localTaskBot", bot ? Boolean.TRUE : null);
    }

    private static void check(boolean passed, String caseName) {
        if (!passed) throw new AssertionError(caseName);
    }
}

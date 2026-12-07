package io.ccgui.mobile.preview;

import org.json.JSONArray;
import org.json.JSONObject;

final class ConversationTest {
    private static int checks;

    public static void main(String[] args) {
        Conversation existing = Conversation.fromSession(RemoteClient.object("engine", "codex", "workspacePath", "D:/test",
                "sessionId", "abc", "customTitle", "Demo", "provider", "selected", "model", "channel/model", "effort", "high"));
        JSONObject request = existing.pageArgs(14L, false);
        check(request.optInt("limit") == 16 && request.optInt("mobilePageBytes") == 256 * 1024
                && !request.has("mobileTextBytes"), "history requests a bounded page with activity details");
        check(request.optLong("beforeSeq") == 14L, "cursor passes unchanged");
        JSONObject send = existing.sendArgs("run-1", " 中文🙂\n");
        check(send.optString("prompt").equals(" 中文🙂\n"), "send keeps original prompt");
        check(send.optString("sessionId").equals("abc") && send.optString("providerId").equals("selected"), "resume keeps identity and channel");

        existing.installPage(page(10L, row(10, "user", "recent"), row(11, "unsupported", "omitted"), row(12, "assistant", "回复🙂")), null);
        check(existing.loaded && existing.olderBefore == 10 && existing.size() == 2, "first page skips unsupported rows only");
        int inserted = existing.installPage(page(5L, row(5, "assistant", "earlier"), row(10, "user", "duplicate")), 10L);
        check(inserted == 1 && existing.get(0).seq == 5 && existing.get(1).seq == 10, "older page prepends without duplicate");
        existing.installPage(page(5L, row(4, "user", "oldest")), 5L);
        check(existing.olderBefore == null && existing.get(0).seq == 4, "non-progressing cursor cannot loop");

        Conversation.Run run = existing.begin("run-1", "question");
        existing.delta(run, "你");
        existing.delta(run, "好🙂");
        existing.snapshot(run, "你好🙂");
        check(existing.get(existing.size() - 2).original().equals("你好🙂"), "deltas preserve Chinese and emoji");
        check(existing.get(existing.size() - 1).original().equals("你好🙂"), "distinct repeated blocks are preserved");
        existing.finish(run);
        existing.installPage(page(10L, row(10, "user", "recent"), row(12, "assistant", "回复🙂"), row(13, "user", "question"),
                row(14, "assistant", "你好🙂"), row(15, "assistant", "你好🙂")), null);
        check(!existing.hasUnreconciledHistory() && existing.size() == 7 && existing.get(0).seq == 4, "canonical read does not duplicate live text or erase earlier pages");

        Conversation.Run lost = existing.begin("run-2", "recover");
        existing.delta(lost, "second half🙂");
        existing.needsSync = true;
        existing.finish(lost);
        existing.installPage(page(10L, row(10, "user", "recent"), row(15, "assistant", "你好🙂"), row(21, "user", "recover"),
                row(22, "assistant", "first and second half🙂")), null);
        check(!existing.hasUnreconciledHistory() && existing.get(existing.size() - 1).original().equals("first and second half🙂"), "resync replaces partial live output from saved history");

        int count = existing.size();
        Conversation.Run rejected = existing.begin("run-3", "draft");
        existing.abandon(rejected);
        check(existing.size() == count && existing.active == null, "confirmed rejection removes only its provisional row");

        Conversation.Line large = new Conversation.Line(0, "assistant", repeat('x', Conversation.PREVIEW_CHARS - 1) + "🙂tail");
        String first = large.preview(false);
        check(first.length() == Conversation.PREVIEW_CHARS - 1, "preview does not split a surrogate pair");
        check((first + large.part(first.length(), large.length())).equals(large.original()), "full text remains intact across preview pages");
        detailsFollowTheTranscript();
        anonymousToolPatchesRespectActiveCalls();
        assistantPreviewHidesOnlyTrailingCitationMetadata();
        reconnectRetainsObservedToolsUntilSavedHistoryHasThem();
        reconnectBeforeFinalReplyKeepsActivities();
        reconnectRetainsPreviouslyLoadedTools();
        conversationInfoDoesNotChangeSendOptions();
        System.out.println("Conversation: " + checks + " checks passed");
    }

    private static void assistantPreviewHidesOnlyTrailingCitationMetadata() {
        String block = "<oai-mem-citation>\n<citation_entries>\nexample.md:1-2|note=[example]\n</citation_entries>\n"
                + "<rollout_ids>\n01234567-89ab-cdef-0123-456789abcdef\n</rollout_ids>\n</oai-mem-citation>";
        String answer = "已完成🙂\n\n" + block;
        Conversation.Line saved = new Conversation.Line(1, "assistant", answer);
        check(saved.preview(false).equals("已完成🙂") && saved.original().equals(answer), "assistant hides citation metadata without changing history");
        String compact = "已完成🙂 " + block.replace('\n', ' ');
        check(new Conversation.Line(1, "assistant", compact).preview(false).equals("已完成🙂"), "single-line citation tails stay hidden");
        check(new Conversation.Line(-1, "assistant", "已完成🙂 <oai-mem-").preview(true).equals("已完成🙂"),
                "a partial single-line citation tail stays hidden while streaming");
        check(new Conversation.Line(1, "user", answer).preview(false).equals(answer), "user text remains unchanged");
        String fenced = "示例：\n~~~xml\n" + block + "\n~~~";
        check(new Conversation.Line(1, "assistant", fenced).preview(false).equals(fenced), "literal code remains visible");
        String openFence = "示例：\n~~~xml\n" + block;
        check(new Conversation.Line(-1, "assistant", openFence).preview(true).equals(openFence), "streamed fenced code remains visible");
        String inline = "`sample <oai-mem-";
        check(new Conversation.Line(-1, "assistant", inline).preview(true).equals(inline), "streamed inline code remains visible");
        String code = "~~~xml\nexample\n~~~";
        check(new Conversation.Line(1, "assistant", code + "\n\n" + block).preview(false).equals(code), "a citation following closed code is hidden");
        String followed = answer + "\n\n后续说明";
        check(new Conversation.Line(1, "assistant", followed).preview(false).equals(followed), "metadata-shaped content inside an answer is preserved");
        Conversation.Line live = new Conversation.Line(-1, "assistant", "已完成🙂\n\n");
        live.append(block.substring(0, 8));
        check(live.preview(true).equals("已完成🙂"), "a split citation marker does not flash while streaming");
        live.append(block.substring(8, block.length() - 6));
        check(live.preview(true).equals("已完成🙂"), "incomplete citation metadata stays hidden while streaming");
        live.append(block.substring(block.length() - 6));
        check(live.preview(false).equals("已完成🙂"), "completed streaming reply still hides citation metadata");
        check(live.part(0, live.displayLength(false)).equals("已完成🙂"), "the full message view uses the same visible text");
    }

    private static void reconnectRetainsObservedToolsUntilSavedHistoryHasThem() {
        Conversation conversation = new Conversation("codex", "D:/test", "reconnect", "Reconnect", null, null, null, null);
        conversation.installPage(page(null), null);
        Conversation.Run run = conversation.begin("run-reconnect", "inspect");
        conversation.tool(run, RemoteClient.object("role", "tool", "text", "Read", "toolCallId", "call-1",
                "args", RemoteClient.object("path", "demo.txt")));
        conversation.tool(run, RemoteClient.object("role", "tool", "text", "Read", "toolCallId", "call-1",
                "patch", true, "result", "found it"));
        conversation.delta(run, "answer");
        conversation.finish(run);
        conversation.needsSync = true;
        JSONObject textOnly = page(null, row(1, "user", "inspect"), row(3, "assistant", "answer"));
        ConversationTimeline timeline = new ConversationTimeline();
        conversation.installPage(textOnly, null);
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && timeline.get(1).toolCount == 1
                && timeline.get(1).details.get(0).original().contains("found it"), "reconnect does not erase observed tool output");
        conversation.installPage(textOnly, null);
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && timeline.get(1).toolCount == 1, "repeated refreshes preserve one observed tool row");
        timeline.get(1).toggle();
        conversation.installPage(page(null, row(1, "user", "inspect"), RemoteClient.object("seq", 2, "role", "tool", "text", "Read",
                "args", RemoteClient.object("path", "demo.txt")), row(3, "assistant", "answer")), null);
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && timeline.get(1).toolCount == 1 && timeline.get(1).details.get(0).seq == 2,
                "saved activity supersedes the observed row without duplication");
        check(timeline.get(1).expanded() && timeline.get(1).details.get(0).original().contains("found it"),
                "saved activity keeps richer observed output and the open disclosure");
        timeline.get(1).toggle();
        timeline.rebuild(conversation);
        check(!timeline.get(1).expanded(), "merging history does not reopen a manually folded tool");
    }

    private static void reconnectBeforeFinalReplyKeepsActivities() {
        Conversation conversation = new Conversation("codex", "D:/test", "trail", "Trail", null, null, null, null);
        conversation.installPage(page(null), null);
        Conversation.Run run = conversation.begin("trail-run", "question");
        conversation.tool(run, RemoteClient.object("role", "tool", "text", "Read", "args", RemoteClient.object("path", "a.txt")));
        conversation.finish(run);
        conversation.needsSync = true;
        conversation.installPage(page(null, row(1, "user", "question")), null);
        check(conversation.size() == 2 && conversation.get(1).isDetail(), "a partial saved page cannot erase trailing tool calls");
        conversation.installPage(page(null, row(1, "user", "question"), row(3, "assistant", "final answer")), null);
        ConversationTimeline timeline = new ConversationTimeline();
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && timeline.get(1).toolCount == 1 && timeline.get(2).line.original().equals("final answer"),
                "the final saved answer follows the tool calls after reconnect");
    }

    private static void conversationInfoDoesNotChangeSendOptions() {
        Conversation conversation = new Conversation("codex", "D:/test", "info", "Info", null, "selected", "medium", null);
        conversation.installPage(page(null, RemoteClient.object("seq", 8, "role", "assistant", "text", "answer",
                "model", "reported", "effort", "high")), null);
        conversation.updateInfo(RemoteClient.object("model", "saved", "effort", "low", "mobilePermissionMode", "auto"));
        check("reported".equals(conversation.displayModel()) && "high".equals(conversation.displayEffort()),
                "recorded assistant settings take priority over saved choices");
        check("auto".equals(conversation.mobilePermissionMode), "mobile mode is the returned host value");
        JSONObject send = conversation.sendArgs("info-run", "question");
        check("selected".equals(send.optString("model")) && "medium".equals(send.optString("effort")) && !send.has("permission"),
                "viewing details cannot change the send options or permissions");
    }

    private static void reconnectRetainsPreviouslyLoadedTools() {
        Conversation conversation = new Conversation("codex", "D:/test", "cached", "Cached", null, null, null, null);
        JSONObject prompt = row(1, "user", "inspect");
        JSONObject tool = RemoteClient.object("seq", 2, "role", "tool", "text", "Read", "result", "cached tool result");
        JSONObject answer = row(3, "assistant", "answer");
        conversation.installPage(page(null, prompt, tool, answer), null);
        conversation.installPage(page(null, prompt, answer), null);
        ConversationTimeline timeline = new ConversationTimeline();
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && timeline.get(1).details.get(0).original().contains("cached tool result"),
                "reconnecting with sparse history retains previously downloaded tool results");
        conversation.installPage(page(null, prompt, tool, answer), null);
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && timeline.get(1).toolCount == 1, "canonical history merges with the tool cache");
    }

    private static void detailsFollowTheTranscript() {
        Conversation conversation = new Conversation("claude", "D:/test", "details", "Details", null, null, null, null);
        JSONObject saved = page(null, row(1, "user", "question"), row(2, "thinking", "thinking 🙂"),
                RemoteClient.object("seq", 3, "role", "tool", "text", "Read", "path", "demo.txt",
                        "args", RemoteClient.object("file_path", "demo.txt"), "result", "output"), row(4, "assistant", "answer"));
        conversation.installPage(saved, null);
        check(conversation.size() == 4 && !conversation.get(0).isDetail() && !conversation.get(3).isDetail(), "details never replace answer text");
        check(conversation.get(1).isDetail() && !conversation.get(1).expanded && !conversation.get(2).expanded,
                "saved thought and tool start folded");
        check(conversation.get(2).detailName.equals("Read") && conversation.get(2).original().contains("demo.txt")
                && conversation.get(2).original().contains("output"), "saved tool includes title, arguments and output");
        conversation.get(2).expanded = true;
        conversation.installPage(saved, null);
        check(conversation.get(2).expanded && !conversation.get(1).expanded, "reloading a page does not expand other details");

        Conversation.Run run = conversation.begin("run-details", "next question");
        conversation.thinking(run, "读");
        conversation.thinking(run, "配置🙂");
        Conversation.Line thought = conversation.get(conversation.size() - 1);
        check(thought.original().equals("读配置🙂") && !thought.expanded, "thought deltas append to one folded row");
        conversation.tool(run, RemoteClient.object("role", "tool", "text", "Read", "toolCallId", "first"));
        Conversation.Line firstTool = conversation.get(conversation.size() - 1);
        conversation.tool(run, RemoteClient.object("role", "tool", "text", "Read", "toolCallId", "second"));
        Conversation.Line secondTool = conversation.get(conversation.size() - 1);
        secondTool.expanded = true;
        int count = conversation.size();
        conversation.tool(run, RemoteClient.object("role", "tool", "text", "Read", "toolCallId", "second", "patch", true,
                "args", RemoteClient.object("file_path", "second.txt")));
        conversation.tool(run, RemoteClient.object("role", "tool_result", "toolCallId", "second", "text", "second output"));
        check(conversation.size() == count && secondTool.expanded && !firstTool.expanded
                && !firstTool.original().contains("second"), "tool patches update the correct row without toggling disclosure");
        check(secondTool.original().contains("second.txt") && secondTool.original().contains("second output"), "partial tool patches retain arguments and result");
        conversation.delta(run, "done");
        check(!conversation.get(conversation.size() - 1).isDetail(), "the final answer remains outside disclosure");
        conversation.finish(run);
        conversation.installPage(page(null, row(4, "assistant", "answer"), row(5, "user", "next question"), row(6, "thinking", "读配置🙂"),
                row(7, "tool", "Read"), row(8, "tool", "Read"), row(9, "assistant", "done")), null);
        check(!conversation.hasUnreconciledHistory() && conversation.size() == 9, "reconciliation uses text without duplicating activity");
    }

    private static JSONObject page(Long cursor, JSONObject... rows) {
        JSONArray messages = new JSONArray();
        for (JSONObject row : rows) messages.put(row);
        return RemoteClient.object("messages", messages, "nextBefore", cursor, "byteLimitApplied", true);
    }

    private static void anonymousToolPatchesRespectActiveCalls() {
        Conversation conversation = new Conversation("codex", "D:/test", null, "Codex", null, null, null, null);
        Conversation.Run run = conversation.begin("codex-tools", null);
        JSONObject call = RemoteClient.object("role", "tool", "text", "command", "args", RemoteClient.object("command", "test"));
        JSONObject patch = RemoteClient.object("role", "tool", "text", "command", "patch", true,
                "result", RemoteClient.object("exitCode", 0, "aggregatedOutput", "result"));
        conversation.tool(run, call);
        conversation.tool(run, patch);
        check(conversation.size() == 1 && conversation.get(0).original().contains("aggregatedOutput"), "Codex output updates one pending command");
        conversation.tool(run, call);
        conversation.tool(run, call);
        conversation.tool(run, patch);
        check(conversation.size() == 4 && !conversation.get(1).original().contains("exitCode")
                && !conversation.get(2).original().contains("exitCode"), "ambiguous command output does not overwrite another call");
        check("tool_result".equals(conversation.get(3).role) && !conversation.get(3).expanded, "standalone tool result starts folded");
    }

    private static JSONObject row(int seq, String role, String value) {
        return RemoteClient.object("seq", seq, "role", role, "text", value);
    }

    private static String repeat(char value, int length) {
        char[] chars = new char[length];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }

    private static void check(boolean passed, String caseName) {
        if (!passed) throw new AssertionError(caseName);
        checks++;
    }
}

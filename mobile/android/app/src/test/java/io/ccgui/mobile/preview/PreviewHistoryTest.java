package io.ccgui.mobile.preview;

import java.util.Arrays;

import org.json.JSONArray;
import org.json.JSONObject;

final class PreviewHistoryTest {
    private static int checks;

    public static void main(String[] args) {
        recentSessionsAreLimitedPerWorkspace();
        workspacePagesOnlyAppendNewSessionsFromTheSelectedFolder();
        processRowsKeepTheirAnchorsAndDisclosureAcrossPages();
        openedLiveProcessStaysOpenAfterReconciliation();
        crossingIntoTheTopLoadsOncePerGesture();
        flingCanLoadWhenItSettlesAtTheTop();
        pullingOnAShortListLoadsAtTheThreshold();
        programmaticScrollDoesNotLoadHistory();
        upwardScrollPrefetchesBeforeTheTop();
        historyReadsRespectSessionAndLoadingState();
        browsingEarlierTakesPriorityOverRefreshingRecentMessages();
        invisibleEarlierPagesRetainTheirContinuation();
        historyContinuesPastVisibleRepliesUntilThePrompt();
        refreshingBridgesBackToThePreviouslyLoadedPoint();
        aSecondRefreshBridgesBothMissingRanges();
        aBridgeCanExtendTheOldestCursor();
        overlappingAndEmptyLatestPagesKeepKnownHistory();
        newestSavedReplyAppearsWhileLiveHistoryReconciles();
        earlierBatchesKeepTheHostByteBudget();
        System.out.println("PreviewHistory: " + checks + " checks passed");
    }

    private static void workspacePagesOnlyAppendNewSessionsFromTheSelectedFolder() {
        String path = "D:/Work/First";
        JSONObject newest = session(path, "codex", "newest", 300);
        JSONObject earlier = session("d:\\work\\first\\", "claude", "earlier", 200);
        JSONObject other = session("D:/Work/Other", "codex", "other", 400);
        JSONObject cursor = RemoteClient.object("updatedAt", 300, "engine", "codex", "sessionId", "newest");
        JSONObject first = RemoteClient.object("sessions", new JSONArray().put(newest).put(other), "nextCursor", cursor);
        SessionDirectory.Pages pages = new SessionDirectory.Pages();
        check(pages.appendPage(first, path) && pages.rows.equals(Arrays.asList(newest)), "only the selected workspace is appended");
        check(pages.hasMore && pages.after == cursor, "first page retains a cursor for the next query");
        check(!pages.appendPage(first, path), "a repeated cursor cannot loop");
        JSONObject last = RemoteClient.object("sessions", new JSONArray().put(newest).put(earlier), "nextCursor", JSONObject.NULL);
        check(pages.appendPage(last, path) && !pages.hasMore && pages.rows.equals(Arrays.asList(newest, earlier)),
                "the final page ignores duplicates and keeps path aliases");

        SessionDirectory.Pages cache = new SessionDirectory.Pages();
        SessionDirectory.Workspace workspace = new SessionDirectory.Workspace(path, "First");
        for (int index = 0; index < SessionDirectory.PAGE_SIZE + 1; index++) {
            workspace.sessions.add(session(path, "codex", "cached-" + index, 500 - index));
        }
        cache.appendCached(workspace);
        check(cache.hasMore && cache.rows.size() == SessionDirectory.PAGE_SIZE, "an older host shows one page of the cache");
        workspace.sessions.clear();
        cache.appendCached(workspace);
        check(!cache.hasMore && cache.rows.size() == SessionDirectory.PAGE_SIZE + 1, "refresh cannot shift cached page boundaries");
    }

    private static void recentSessionsAreLimitedPerWorkspace() {
        String firstPath = "D:\\Work\\First";
        String firstAlias = "d:/work/FIRST/";
        String secondPath = "D:/Work/Second";
        JSONArray locations = new JSONArray()
                .put(RemoteClient.object("path", firstPath, "name", "First"))
                .put(RemoteClient.object("path", firstAlias, "name", "First alias"))
                .put(RemoteClient.object("path", secondPath, "name", "Second"));
        JSONObject firstOldest = session(firstPath, "codex", "oldest", 100);
        JSONObject firstThird = session(firstAlias, "codex", "shared", 200);
        JSONObject firstThirdDuplicate = session(firstPath, "codex", "shared", 200);
        JSONObject firstSecond = session(firstAlias, "codex", "second", 300);
        JSONObject firstNewest = session(firstPath, "claude", "shared", 400);
        JSONObject secondOldest = session(secondPath, "claude", "other-oldest", 500);
        JSONObject secondThird = session(secondPath, "claude", "other-third", 600);
        JSONObject secondSecond = session(secondPath, "claude", "other-second", 700);
        JSONObject secondNewest = session(secondPath, "claude", "other-newest", 800);
        JSONArray saved = new JSONArray().put(firstOldest).put(secondSecond).put(firstThird)
                .put(secondNewest).put(firstNewest).put(firstThirdDuplicate).put(secondOldest).put(firstSecond).put(secondThird);

        SessionDirectory directory = new SessionDirectory(locations, saved);
        SessionDirectory.Workspace first = directory.workspace(firstPath);
        SessionDirectory.Workspace second = directory.workspace(secondPath);
        check(directory.workspaces().size() == 2 && first != null && second != null
                && directory.workspace(firstAlias) == first, "Windows path variants resolve to one workspace");
        JSONObject shared = directory.session("codex", "shared");
        check((shared == firstThird || shared == firstThirdDuplicate) && directory.session("claude", "shared") == firstNewest,
                "sessions with the same ID on different engines remain distinct");
        check(first.recent().equals(Arrays.asList(firstNewest, firstSecond, shared)),
                "first workspace shows three unique sessions in recency order");
        check(second.recent().equals(Arrays.asList(secondNewest, secondSecond, secondThird)),
                "second workspace has its own three most recent sessions");
        check(first.sessions.equals(Arrays.asList(firstNewest, firstSecond, shared, firstOldest))
                && second.sessions.equals(Arrays.asList(secondNewest, secondSecond, secondThird, secondOldest)),
                "both full lists remain available after reading the recent lists");
    }

    private static void processRowsKeepTheirAnchorsAndDisclosureAcrossPages() {
        Conversation conversation = conversation("history");
        ConversationTimeline timeline = new ConversationTimeline();
        JSONObject question = row(9, "user", "Read the file");
        JSONObject thinking = row(10, "thinking", "Find the file");
        JSONObject tool = row(11, "tool", "Read");
        JSONObject result = row(12, "tool_result", "File contents");
        JSONObject answer = row(13, "assistant", "I read the file");
        JSONObject nextThinking = row(14, "thinking", "Verify the contents");
        conversation.installPage(page(12L, result, answer, nextThinking), null);
        Conversation.Line resultAnchor = conversation.get(0);
        Conversation.Line answerAnchor = conversation.get(1);
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && timeline.get(0).isProcess() && !timeline.get(0).expanded(),
                "the latest page starts with a collapsed process row");
        timeline.get(0).toggle();
        check(timeline.get(0).expanded(), "toggling the process row reveals its details");

        conversation.installPage(page(null, question, thinking, tool), 12L);
        timeline.rebuild(conversation);
        check(timeline.size() == 4 && !timeline.get(0).isProcess(), "prepending the earlier page adds the user row");
        ConversationTimeline.Row process = timeline.get(1);
        check(process.isProcess() && process.details.size() == 3 && process.toolCount == 1,
                "thinking, tool call and result form one process row across pages");
        check(process.details.get(0) == conversation.get(1) && process.details.get(1) == conversation.get(2)
                && process.details.get(2) == resultAnchor, "the combined row preserves transcript order");
        check(process.expanded() && timeline.indexOf(resultAnchor) == 1 && timeline.indexOf(answerAnchor) == 2,
                "prepending preserves expansion and resolves anchors to their new row positions");
        check(!timeline.get(2).isProcess() && timeline.get(2).line == answerAnchor
                && timeline.get(3).isProcess() && !timeline.get(3).expanded(),
                "a normal message separates process rows with independent disclosure");

        process.toggle();
        timeline.rebuild(conversation);
        check(!timeline.get(1).expanded(), "collapsing the combined row persists after a rebuild");
        timeline.get(1).toggle();
        conversation.installPage(page(null, question, thinking, tool, result, answer, nextThinking), null);
        timeline.rebuild(conversation);
        check(conversation.get(3) == resultAnchor && timeline.indexOf(resultAnchor) == 1
                && timeline.indexOf(answerAnchor) == 2 && timeline.get(1).expanded(),
                "unchanged rows retain their identity, anchors and expansion on refresh");
    }

    private static void crossingIntoTheTopLoadsOncePerGesture() {
        HistoryEdge edge = new HistoryEdge();
        edge.begin(40, true);
        edge.scrollState(true, true);
        check(!edge.arrive(true), "touching a list already at the top does not load history");
        check(!edge.arrive(false), "leaving the top does not load history");
        check(edge.arrive(true), "scrolling back into the top during a touch loads history");
        check(!edge.arrive(false) && !edge.arrive(true) && !edge.pull(100, true, 24),
                "crossing again or pulling during the same gesture cannot load a second page");
        edge.reset();
        edge.begin(40, false);
        edge.scrollState(true, false);
        check(!edge.pull(100, true, 24) && edge.arrive(true),
                "a fresh gesture starting below the top loads history by crossing the edge");
    }

    private static void flingCanLoadWhenItSettlesAtTheTop() {
        HistoryEdge edge = new HistoryEdge();
        edge.begin(100, false);
        edge.scrollState(true, false);
        check(!edge.arrive(false), "a drag below the top does not load history");
        edge.release();
        check(edge.scrollState(false, true), "a fling settling at the top loads history even without a final position callback");
        check(!edge.scrollState(false, true) && !edge.arrive(true), "settling consumes only one request");

        edge.begin(100, false);
        edge.scrollState(true, false);
        check(!edge.scrollState(false, false), "stopping away from the top cannot load history");
        edge.scrollState(true, false);
        check(edge.arrive(true), "a finger still on the list may continue scrolling after a pause");
    }

    private static void openedLiveProcessStaysOpenAfterReconciliation() {
        Conversation conversation = conversation("live-process");
        ConversationTimeline timeline = new ConversationTimeline();
        Conversation.Run run = conversation.begin("run", "Read the file");
        conversation.thinking(run, "Locate the file");
        conversation.tool(run, RemoteClient.object("role", "tool", "text", "Read", "toolCallId", "read-1"));
        conversation.delta(run, "Done");
        timeline.rebuild(conversation);
        check(timeline.size() == 3 && !timeline.get(1).expanded(), "live thought and tool share a folded process row");
        timeline.get(1).toggle();
        conversation.finish(run);
        conversation.installPage(page(null, row(1, "user", "Read the file"), row(2, "thinking", "Locate the file"),
                RemoteClient.object("seq", 3, "role", "tool", "text", "Read", "toolCallId", "read-1"),
                row(4, "assistant", "Done")), null);
        timeline.rebuild(conversation);
        check(!conversation.hasUnreconciledHistory() && timeline.get(1).expanded(),
                "the folded state survives replacing a live turn with its saved copy");
    }

    private static void pullingOnAShortListLoadsAtTheThreshold() {
        HistoryEdge edge = new HistoryEdge();
        edge.begin(100, true);
        check(!edge.pull(90, true, 24) && !edge.pull(123, true, 24) && !edge.pull(124, false, 24),
                "pulling requires downward movement to the threshold while still at the top");
        check(edge.pull(124, true, 24), "a short list loads history without leaving the top");
        edge.scrollState(true, true);
        check(!edge.pull(150, true, 24) && !edge.arrive(false) && !edge.arrive(true),
                "pulling or crossing again after a successful pull cannot load a second page");
        edge.reset();
        edge.begin(100, true);
        check(edge.pull(124, true, 24), "a new short-list pull can load another page");
    }

    private static void programmaticScrollDoesNotLoadHistory() {
        HistoryEdge edge = new HistoryEdge();
        edge.scrollState(true, false);
        check(!edge.arrive(false) && !edge.arrive(true), "scrolling without a touch cannot load history");
        edge.scrollState(false, false);
        edge.begin(100, false);
        check(!edge.arrive(true), "arriving at the top without touch scrolling cannot load history");
        edge.release();
        edge.scrollState(true, false);
        check(!edge.arrive(true), "scrolling to the top after a tap cannot load history");
        edge.reset();
        edge.begin(100, true);
        edge.reset();
        check(!edge.pull(150, true, 24), "motion after a cancelled pull cannot load history");
    }

    private static void upwardScrollPrefetchesBeforeTheTop() {
        HistoryEdge edge = new HistoryEdge();
        edge.begin(100, false);
        edge.scrollState(true, false);
        check(!edge.approach(false, true), "scrolling far from the upper edge does not request history");
        check(!edge.approach(true, false), "layout changes and downward scrolling do not request history");
        check(edge.approach(true, true), "upward scrolling prefetches while still below the top");
        check(!edge.approach(true, true), "a single pass through the prefetch zone requests once");
        edge.approach(false, false);
        check(edge.approach(true, true), "leaving the zone permits prefetching the next older page");
    }

    private static void historyReadsRespectSessionAndLoadingState() {
        Conversation draft = conversation(null);
        draft.needsSync = true;
        check(!draft.shouldReadLatest() && !draft.canReadEarlier(), "an unsaved conversation cannot read history");

        Conversation saved = conversation("history");
        check(saved.shouldReadLatest() && !saved.canReadEarlier(), "a saved conversation reads the latest page first");
        saved.installPage(page(10L, row(10, "assistant", "Latest answer")), null);
        check(!saved.shouldReadLatest() && saved.canReadEarlier(), "a loaded conversation can use its earlier-page cursor");
        saved.needsSync = true;
        check(saved.shouldReadLatest(), "a saved conversation needing synchronization can reread the latest page");
        int latest = saved.beginPage(null);
        check(!saved.shouldReadLatest() && saved.canReadEarlier(), "recent history can refresh while earlier history remains accessible");
        int earlier = saved.beginPage(10L);
        check(!saved.canReadEarlier() && saved.isCurrentPage(null, latest) && saved.isCurrentPage(10L, earlier),
                "each history direction tracks a separate in-flight request");
        saved.invalidatePages();
        check(!saved.isCurrentPage(null, latest) && !saved.isCurrentPage(10L, earlier), "disconnect invalidates both pending requests");
        earlier = saved.beginPage(10L);
        saved.installPage(page(15L, row(15, "assistant", "Disjoint refreshed page")), null);
        check(!saved.isCurrentPage(10L, earlier) && saved.canReadEarlier(), "a disjoint refresh supersedes the pending earlier request");
        Conversation.Run run = saved.begin("run", null);
        check(!saved.shouldReadLatest(), "an active run defers rereading the latest page");
        saved.finish(run);
        check(saved.shouldReadLatest(), "the deferred latest-page read becomes eligible after the run finishes");
        saved.installPage(page(null, row(8, "user", "Oldest question"), row(10, "assistant", "Latest answer"),
                row(14, "user", "Earlier question")), 15L);
        check(!saved.canReadEarlier(), "reaching the oldest page disables earlier reads");
    }

    private static void browsingEarlierTakesPriorityOverRefreshingRecentMessages() {
        Conversation saved = conversation("history");
        Conversation.HistoryRequest initial = saved.historyRequestAtTop();
        check(initial != null && initial.before == null, "an unloaded conversation can request the recent page");
        saved.installPage(page(10L, row(10, "assistant", "Latest answer")), null);
        saved.needsSync = true;
        HistoryEdge edge = new HistoryEdge();
        edge.begin(40, false);
        edge.scrollState(true, false);
        check(edge.arrive(true), "scrolling to the top requests a page");
        Conversation.HistoryRequest earlier = saved.historyRequestAtTop();
        check(earlier != null && Long.valueOf(10).equals(earlier.before) && !earlier.force,
                "a pending recent-page refresh must not replace the earlier-page request");
        check(saved.pageArgs(earlier.before, earlier.force).optLong("beforeSeq", -1L) == 10,
                "the request sends the desktop cursor unchanged");
        saved.installPage(page(8L, row(8, "user", "Earlier question"), row(9, "assistant", "Earlier answer")), earlier.before);
        check(saved.get(0).seq == 8 && saved.get(2).seq == 10 && Long.valueOf(8).equals(saved.olderBefore),
                "the earlier messages are prepended and the next cursor moves towards older history");
    }

    private static void invisibleEarlierPagesRetainTheirContinuation() {
        Conversation saved = conversation("folded-history");
        ConversationTimeline timeline = new ConversationTimeline();
        saved.installPage(page(20L, row(20, "tool_result", "Current output"), row(21, "assistant", "Finished")), null);
        timeline.rebuild(saved);
        Conversation.HistoryRead reading = saved.beginHistoryRead(20L);
        Conversation.Line originalAnchor = saved.get(0);

        int added = saved.installPage(page(18L), 20L);
        timeline.rebuild(saved);
        check(Long.valueOf(18).equals(reading.next(saved, added)),
                "an empty page with an advancing cursor can load the next page");

        added = saved.installPage(page(16L, row(17, "thinking", "An earlier thought")), 18L);
        timeline.rebuild(saved);
        check(Long.valueOf(16).equals(reading.next(saved, added)) && timeline.indexOf(originalAnchor) == 0,
                "extending a folded row continues towards the earlier prompt");
        timeline.get(0).toggle();
        check(Long.valueOf(16).equals(reading.next(saved, added)), "expanding details does not change the turn boundary");

        added = saved.installPage(page(16L, row(15, "user", "An earlier question")), 16L);
        timeline.rebuild(saved);
        check(reading.next(saved, added) == null && timeline.indexOf(originalAnchor) == 1,
                "an earlier message is visible and the old anchor moves without being lost");
        check(!saved.canReadEarlier(), "a repeated cursor cannot cause more requests");
    }

    private static void historyContinuesPastVisibleRepliesUntilThePrompt() {
        Conversation saved = conversation("long-turn");
        Conversation.HistoryRead opening = saved.beginHistoryRead(null);
        saved.installPage(page(30L, row(30, "assistant", "Latest answer")), null);
        check(Long.valueOf(30).equals(opening.next(saved, 0)),
                "opening a conversation fills the latest turn even when its reply is already visible");

        for (long cursor = 30; cursor > 24; cursor--) {
            int added = saved.installPage(page(cursor - 1, row(cursor - 1, "assistant", "Visible fragment")), cursor);
            check(Long.valueOf(cursor - 1).equals(opening.next(saved, added)), "a partial reply does not end the turn read");
        }
        int added = saved.installPage(page(23L, row(23, "user", "Latest prompt")), 24L);
        check(opening.next(saved, added) == null && saved.get(0).seq == 23 && saved.get(saved.size() - 1).seq == 30,
                "the recent turn is complete without requesting previous turns");

        Conversation.HistoryRead earlier = saved.beginHistoryRead(23L);
        added = saved.installPage(page(21L, row(21, "assistant", "Previous answer")), 23L);
        check(Long.valueOf(21).equals(earlier.next(saved, added)), "an older read ignores the already-loaded latest prompt");
        added = saved.installPage(page(20L, row(20, "user", "Previous prompt")), 21L);
        check(earlier.next(saved, added) == null && saved.canReadEarlier(), "one swipe reaches the preceding turn and leaves the older cursor intact");
    }

    private static void refreshingBridgesBackToThePreviouslyLoadedPoint() {
        Conversation saved = conversation("reconnect");
        saved.installPage(page(9L, row(9, "unsupported", "Hidden entry"), row(10, "user", "Previously loaded question"),
                row(11, "assistant", "Previously loaded answer")), null);
        Conversation.HistoryRead reconnect = saved.beginHistoryRead(null);
        int added = saved.installPage(page(22L, row(22, "unsupported", "Hidden entry"), row(23, "user", "New question"),
                row(24, "assistant", "New answer")), null);
        checkHistory(saved, "a disjoint refresh shows the newest rows immediately and keeps the older prefix", 10, 11, 23, 24);
        check(Long.valueOf(9).equals(saved.olderBefore), "the bridge cursor does not replace the original oldest cursor");

        Long before = reconnect.next(saved, added);
        check(Long.valueOf(22).equals(before), "the bridge starts at the host cursor even when the latest prompt is visible");
        added = saved.installPage(page(17L, row(17, "user", "Later missed question"), row(18, "assistant", "Later missed answer")), before);
        before = reconnect.next(saved, added);
        check(Long.valueOf(17).equals(before), "the bridge follows the next host cursor until it reaches the old tail");
        check(Long.valueOf(9).equals(saved.olderBefore), "a partial bridge keeps the original oldest cursor");

        added = saved.installPage(page(11L, row(11, "assistant", "Updated text for the previously loaded answer"),
                row(12, "user", "First missed question"), row(13, "assistant", "First missed answer")), before);
        check(reconnect.next(saved, added) == null, "refresh stops at the previously loaded tail");
        checkHistory(saved, "the bridge fills the gap and deduplicates the overlapping row by sequence", 10, 11, 12, 13, 17, 18, 23, 24);
        checkOlderCursor(saved, 9L, "browsing earlier resumes at the original oldest host cursor");
    }

    private static void aSecondRefreshBridgesBothMissingRanges() {
        Conversation saved = conversation("two-refreshes");
        JSONObject oldAnswer = row(11, "assistant", "Previously loaded answer");
        JSONObject firstBurst = row(25, "assistant", "First new answer");
        JSONObject partialBridge = row(19, "assistant", "Part of the first missing range");
        saved.installPage(page(10L, row(10, "user", "Previously loaded question"), oldAnswer), null);
        Conversation.HistoryRead firstRefresh = saved.beginHistoryRead(null);
        int added = saved.installPage(page(25L, firstBurst), null);
        Long before = firstRefresh.next(saved, added);
        check(Long.valueOf(25).equals(before), "the first refresh starts bridging from its host cursor");
        added = saved.installPage(page(19L, partialBridge), before);
        check(Long.valueOf(19).equals(firstRefresh.next(saved, added)), "the first bridge still needs an earlier page");

        Conversation.HistoryRead secondRefresh = saved.beginHistoryRead(null);
        added = saved.installPage(page(40L, row(40, "user", "Second new question"), row(41, "assistant", "Second new answer")), null);
        checkHistory(saved, "a second burst is visible while the first bridge is still incomplete", 10, 11, 19, 25, 40, 41);
        before = secondRefresh.next(saved, added);
        check(Long.valueOf(40).equals(before), "the newest missing range starts at the second refresh's host cursor");
        added = saved.installPage(page(19L, partialBridge, firstBurst, row(31, "assistant", "Second missing range")), before);
        checkHistory(saved, "overlap with the first burst and its partial bridge does not duplicate rows", 10, 11, 19, 25, 31, 40, 41);
        before = secondRefresh.next(saved, added);
        check(Long.valueOf(19).equals(before), "bridging the newest range still leaves the first range to complete");

        added = saved.installPage(page(11L, oldAnswer, row(15, "user", "First missing range")), before);
        check(secondRefresh.next(saved, added) == null, "the second refresh stops once both missing ranges are covered");
        checkHistory(saved, "both bridges retain all known rows in sequence order", 10, 11, 15, 19, 25, 31, 40, 41);
        checkOlderCursor(saved, 10L, "bridging both ranges preserves the original oldest cursor");
    }

    private static void aBridgeCanExtendTheOldestCursor() {
        Conversation saved = conversation("extended-history");
        JSONObject oldPrompt = row(10, "user", "Previously loaded question");
        saved.installPage(page(10L, oldPrompt), null);
        Conversation.HistoryRead refresh = saved.beginHistoryRead(null);
        int added = saved.installPage(page(20L, row(20, "assistant", "Latest answer")), null);
        Long before = refresh.next(saved, added);
        check(Long.valueOf(20).equals(before), "the refresh starts bridging from the latest host cursor");

        added = saved.installPage(page(6L, row(6, "unsupported", "Hidden entry"), row(7, "assistant", "Earlier answer"),
                oldPrompt, row(15, "assistant", "Missed answer")), before);
        check(refresh.next(saved, added) == null, "a bridge that extends past the old prefix also completes the refresh");
        checkHistory(saved, "the bridge adds older rows and the missing rows without duplicating the old prompt", 7, 10, 15, 20);
        checkOlderCursor(saved, 6L, "a bridge extending the prefix supplies the new oldest host cursor");
    }

    private static void overlappingAndEmptyLatestPagesKeepKnownHistory() {
        Conversation saved = conversation("overlapping-history");
        JSONObject sharedPrompt = row(11, "user", "Shared question");
        saved.installPage(page(10L, row(10, "assistant", "Previously loaded answer"), sharedPrompt), null);
        JSONObject latest = page(11L, sharedPrompt, row(12, "assistant", "Latest answer"));
        for (int attempt = 0; attempt < 2; attempt++) {
            Conversation.HistoryRead refresh = saved.beginHistoryRead(null);
            int added = saved.installPage(latest, null);
            check(refresh.next(saved, added) == null, "an overlapping latest page needs no bridge");
            checkHistory(saved, "compatible latest pages retain the older prefix and each sequence only once", 10, 11, 12);
            checkOlderCursor(saved, 10L, "overlapping latest pages leave earlier history accessible");
        }

        saved.installPage(page(null), null);
        checkHistory(saved, "an empty latest page keeps known history", 10, 11, 12);
        checkOlderCursor(saved, 10L, "an empty latest page leaves the oldest host cursor intact");
    }

    private static void newestSavedReplyAppearsWhileLiveHistoryReconciles() {
        Conversation saved = conversation("live-bridge");
        saved.installPage(page(1L, row(1, "user", "Cached question"), row(2, "assistant", "Cached answer")), null);
        Conversation.Run run = saved.begin("running", "Observed prompt");
        saved.delta(run, "Observed answer");
        saved.finish(run);

        Conversation.HistoryRead refresh = saved.beginHistoryRead(null);
        saved.installPage(page(8L, row(8, "assistant", "Observed answer"), row(12, "user", "A newer question"),
                row(13, "assistant", "Newer saved response")), null);
        int copies = 0;
        for (int index = 0; index < saved.size(); index++) if ("Observed answer".equals(saved.get(index).original())) copies++;
        check(copies == 1 && saved.lastHistorySeq() == 13L, "newest saved messages arrive immediately without displaying duplicate live text");
        check(saved.hasUnreconciledHistory(), "the unconfirmed live prompt remains pending while the gap is open");
        Long before = refresh.next(saved, 0);
        check(Long.valueOf(8L).equals(before), "live reconciliation uses the same bridge cursor");
        saved.needsSync = true;
        saved.installPage(page(2L, row(2, "assistant", "Cached answer"), row(3, "user", "Observed prompt")), before);
        check(!saved.hasUnreconciledHistory(), "bridging confirms and removes the remaining transient records");
        check(!saved.shouldReadLatest(), "a completed bridge does not trigger another latest query on re-entry");
        checkHistory(saved, "saved and formerly live messages share a single ordered timeline", 1, 2, 3, 8, 12, 13);
    }

    private static void earlierBatchesKeepTheHostByteBudget() {
        Conversation saved = conversation("byte-budget");
        saved.installPage(page(25L, row(25, "assistant", "Latest")), null);
        check(saved.pageArgs(25L, false).optInt("limit") == Conversation.DETAIL_PAGE_MESSAGES,
                "unbudgeted hosts keep the smaller page size");
        JSONObject budgeted = RemoteClient.object("messages", new JSONArray().put(row(25, "assistant", "Latest")),
                "nextBefore", 25L, "byteLimitApplied", true);
        saved.installPage(budgeted, null);
        check(saved.pageArgs(25L, false).optInt("limit") > Conversation.DETAIL_PAGE_MESSAGES
                && saved.pageArgs(25L, false).optInt("mobilePageBytes") == Conversation.PAGE_BYTES,
                "budgeted hosts can return more small messages without increasing the byte budget");
        saved.historyPageLimit = 1;
        check(saved.pageArgs(25L, false).optInt("limit") == 1, "a transport retry keeps the one-row fallback");
    }

    private static Conversation conversation(String sessionId) {
        return new Conversation("codex", "D:/Work/First", sessionId, "History", null, null, null, null);
    }

    private static JSONObject session(String workspace, String engine, String id, long updatedAt) {
        return RemoteClient.object("workspacePath", workspace, "engine", engine, "sessionId", id, "updatedAt", updatedAt);
    }

    private static JSONObject row(long seq, String role, String text) {
        return RemoteClient.object("seq", seq, "role", role, "text", text);
    }

    private static JSONObject page(Long cursor, JSONObject... rows) {
        JSONArray messages = new JSONArray();
        for (JSONObject row : rows) messages.put(row);
        return RemoteClient.object("messages", messages, "nextBefore", cursor);
    }

    private static void checkHistory(Conversation saved, String description, long... expected) {
        long[] actual = new long[saved.size()];
        for (int index = 0; index < actual.length; index++) actual[index] = saved.get(index).seq;
        check(Arrays.equals(expected, actual), description + ": expected " + Arrays.toString(expected) + ", got " + Arrays.toString(actual));
    }

    private static void checkOlderCursor(Conversation saved, long expected, String description) {
        Conversation.HistoryRequest request = saved.historyRequestAtTop();
        check(Long.valueOf(expected).equals(saved.olderBefore)
                && request != null && Long.valueOf(expected).equals(request.before), description);
    }

    private static void check(boolean passed, String description) {
        if (!passed) throw new AssertionError(description);
        checks++;
    }
}

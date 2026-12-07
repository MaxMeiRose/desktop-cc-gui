package io.ccgui.mobile.preview;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Conversation {
    static final int DETAIL_PAGE_MESSAGES = 16;
    private static final int EARLIER_PAGE_MESSAGES = 64;
    static final int PAGE_BYTES = 256 * 1024;
    static final int PREVIEW_CHARS = 4 * 1024;
    static final int DETAIL_CHARS = 16 * 1024;
    private static final String[] TOOL_FIELDS = {"path", "args", "result", "todos", "isError"};

    final String engine;
    final String workspace;
    String title;
    final String provider;
    final String model;
    final String effort;
    final String remotePath;
    private final ComposerOptions.Selection initialOptions;
    String recordedModel;
    String recordedEffort;
    String mobilePermissionMode;
    ComposerOptions.Selection composerSelection;
    private String observedModel;
    private String observedEffort;
    String sessionId;
    String draft = "";
    String workspaceLabel;
    boolean loaded;
    private boolean loadingLatest;
    boolean loadingEarlier;
    private int latestRequest;
    private int earlierRequest;
    boolean needsSync;
    boolean triedCachedLatest;
    boolean cachedPreview;
    Long offlineCacheMiss;
    int historyPageLimit = DETAIL_PAGE_MESSAGES;
    private boolean historyByteBudget;
    private String historyRevision;
    boolean unbound;
    Long olderBefore;
    private Long bridgeBefore;
    private long bridgeFloor;
    Run active;
    Phase lastPhase = Phase.IDLE;
    String settledRun;
    long lastViewed;
    Line scrollAnchor;
    int scrollOffset;
    boolean followLatest = true;
    private final ArrayList<Line> history = new ArrayList<>();
    private final ArrayList<Line> live = new ArrayList<>();
    private ArrayList<Line> visibleLive;
    private long liveAfter = Long.MIN_VALUE;

    Conversation(String engine, String workspace, String sessionId, String title, String provider, String model,
                 String effort, String remotePath) {
        this.engine = engine;
        this.workspace = workspace;
        this.sessionId = sessionId;
        this.title = title;
        this.provider = provider;
        this.model = model;
        this.effort = effort;
        this.remotePath = remotePath;
        initialOptions = new ComposerOptions.Selection(model, effort, null);
        recordedModel = model;
        recordedEffort = effort;
        loaded = sessionId == null;
    }

    static Conversation fromSession(JSONObject row) {
        return new Conversation(text(row, "engine"), text(row, "workspacePath"), text(row, "sessionId"),
                first(text(row, "customTitle"), text(row, "title")), text(row, "provider"),
                text(row, "model"), text(row, "effort"), row.optBoolean("remote") ? text(row, "remotePath") : null);
    }

    JSONObject pageArgs(Long before, boolean force) {
        int limit = before != null && historyByteBudget && historyPageLimit == DETAIL_PAGE_MESSAGES
                ? EARLIER_PAGE_MESSAGES : historyPageLimit;
        JSONObject args = RemoteClient.object("engine", engine, "sessionId", sessionId, "beforeSeq", before,
                "limit", limit, "mobilePageBytes", PAGE_BYTES, "forceReload", force);
        try {
            if (before == null) args.put("mobileHistoryRevision", historyRevision == null ? "" : historyRevision);
            if (remotePath != null) {
                args.put("workspacePath", workspace);
                args.put("remotePath", remotePath);
            }
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        return args;
    }

    JSONObject sendArgs(String runId, String prompt) {
        ComposerOptions.Selection selected = sendOptions();
        return RemoteClient.object("runId", runId, "engine", engine, "workspacePath", workspace,
                "sessionId", sessionId, "prompt", prompt, "model", selected.model, "effort", selected.effort,
                "permission", selected.permission, "providerId", provider, "mobileComposer", selected.permission == null ? null : true);
    }

    ComposerOptions.Selection sendOptions() {
        return composerSelection == null ? initialOptions : composerSelection;
    }

    void chooseOption(ComposerOptions.Field field, String value) {
        composerSelection = sendOptions().select(field, value, model, effort);
    }

    void updateInfo(JSONObject info) {
        recordedModel = first(text(info, "model"), recordedModel);
        recordedEffort = first(text(info, "effort"), recordedEffort);
        mobilePermissionMode = first(text(info, "mobilePermissionMode"), mobilePermissionMode);
    }

    String displayModel() { return first(observedModel, recordedModel); }

    String displayEffort() { return first(observedEffort, recordedEffort); }

    int size() { return history.size() + (visibleLive == null ? live.size() : visibleLive.size()); }

    boolean canSend() { return loaded && !cachedPreview && !unbound && active == null; }

    boolean canStop() {
        return active != null && active.owned && !active.stopping && !active.stopRequested && !active.verifying;
    }

    boolean shouldReadLatest() { return sessionId != null && active == null && !loadingLatest && (!loaded || needsSync); }

    boolean canReadEarlier() { return sessionId != null && loaded && !loadingEarlier && earlierCursor() != null; }

    private Long earlierCursor() { return bridgeBefore == null ? olderBefore : bridgeBefore; }

    boolean hasHistoryGap() { return bridgeBefore != null; }

    boolean replyHistoryComplete(Line line) { return bridgeBefore == null || line.seq >= 0 && line.seq <= bridgeFloor; }

    boolean gapSeparates(Line older, Line newer) {
        return bridgeBefore != null && older != null && older.seq >= 0 && older.seq <= bridgeFloor && newer.seq > bridgeFloor;
    }

    boolean historyLoading() { return loadingLatest || loadingEarlier; }

    boolean pageLoading(Long before) { return before == null ? loadingLatest : loadingEarlier; }

    int beginPage(Long before) {
        if (before == null) {
            loadingLatest = true;
            return ++latestRequest;
        }
        loadingEarlier = true;
        return ++earlierRequest;
    }

    boolean isCurrentPage(Long before, int ticket) { return ticket == (before == null ? latestRequest : earlierRequest); }

    void endPage(Long before) {
        if (before == null) loadingLatest = false;
        else loadingEarlier = false;
    }

    void invalidatePages() {
        latestRequest++;
        loadingLatest = false;
        invalidateEarlierPage();
    }

    private void invalidateEarlierPage() {
        earlierRequest++;
        loadingEarlier = false;
    }

    static final class HistoryRequest {
        final Long before;
        final boolean force;

        HistoryRequest(Long before, boolean force) {
            this.before = before;
            this.force = force;
        }
    }

    HistoryRequest historyRequestAtTop() {
        if (canReadEarlier()) return new HistoryRequest(earlierCursor(), false);
        return shouldReadLatest() ? new HistoryRequest(null, needsSync) : null;
    }

    HistoryRead beginHistoryRead(Long before) { return new HistoryRead(before == null); }

    static final class HistoryRead {
        private final boolean recent;
        HistoryRead(boolean recent) { this.recent = recent; }

        Long next(Conversation conversation, int added) {
            if (!conversation.canReadEarlier()) return null;
            if (conversation.bridgeBefore != null) return conversation.bridgeBefore;
            List<Line> history = conversation.history;
            int check = recent ? history.size() : Math.min(added, history.size());
            for (int index = 0; index < check; index++) {
                if ("user".equals(history.get(index).role)) return null;
            }
            return conversation.olderBefore;
        }
    }

    Line get(int index) {
        if (index < history.size()) return history.get(index);
        return (visibleLive == null ? live : visibleLive).get(index - history.size());
    }

    long lastHistorySeq() { return history.isEmpty() ? Long.MIN_VALUE : history.get(history.size() - 1).seq; }

    enum Phase {
        IDLE, SENDING, RUNNING, STREAMING, DESKTOP_ACTION, STOPPING, VERIFYING, FINISHED, FAILED
    }

    Phase phase() {
        if (active == null) return lastPhase;
        if (active.verifying) return Phase.VERIFYING;
        if (active.stopping || active.stopRequested) return Phase.STOPPING;
        if (active.awaitingAck && !active.seen) return Phase.SENDING;
        return active.phase;
    }

    Run begin(String id, String prompt) {
        if (live.isEmpty()) liveAfter = lastHistorySeq();
        Run run = new Run(id, prompt, live.size());
        lastPhase = Phase.IDLE;
        if (prompt != null) {
            if (sessionId == null) {
                String firstLine = prompt.trim().split("\\R", 2)[0];
                int end = firstLine.offsetByCodePoints(0, Math.min(80, firstLine.codePointCount(0, firstLine.length())));
                if (end > 0) title = firstLine.substring(0, end);
            }
            appendLive(run, "user", prompt);
        }
        active = run;
        return run;
    }

    void abandon(Run run) {
        if (active != run) return;
        while (live.size() > run.start) {
            Line removed = live.remove(live.size() - 1);
            if (visibleLive != null) visibleLive.remove(removed);
        }
        finish(run);
        lastPhase = Phase.FAILED;
    }

    void finish(Run run) {
        if (active != run) return;
        active = null;
        settledRun = run.id;
    }

    boolean acceptEvent(JSONObject event) {
        String runId = text(event, "runId");
        if (runId == null || !engine.equals(text(event, "engine"))) return false;
        String kind = event.optString("kind");
        String session = first(text(event, "sessionId"), "session".equals(kind) ? text(event, "data") : null);
        String originWorkspace = text(event, "workspacePath");
        if ((originWorkspace != null && !SessionDirectory.samePath(workspace, originWorkspace))
                || (session != null && sessionId != null && !sessionId.equals(session))) return false;

        Run run = active;
        if (run == null || !runId.equals(run.id)) {
            if (sessionId == null || !sessionId.equals(session)) return false;
            if (run != null) {
                if (run.awaitingAck && !event.has("localTaskId") && transcript(kind, event)) {
                    if (run.early.size() < 128) run.early.add(event);
                    else needsSync = true;
                }
                return false;
            }
            if (runId.equals(settledRun) && !"turn_resumed".equals(kind)) return false;
            if (!(transcript(kind, event) || "turn_resumed".equals(kind))) return false;
            run = begin(runId, null);
        }

        long seq = event.optLong("seq", Long.MIN_VALUE);
        if (seq != Long.MIN_VALUE && seq <= run.lastEvent) return false;
        if (seq != Long.MIN_VALUE) run.lastEvent = seq;
        run.seen = true;
        if (run.verifying) run.phase = Phase.RUNNING;
        run.verifying = false;
        if (sessionId == null && session != null) {
            sessionId = session;
            unbound = false;
        }
        String content = first(text(event, "data"), "");
        switch (kind) {
            case "local_task_prompt":
                if (!run.owned && !content.isEmpty()) appendLive(run, "user", content);
                break;
            case "delta":
                delta(run, content);
                break;
            case "thinking":
                thinking(run, content);
                break;
            case "message":
                JSONObject row = event.optJSONObject("data");
                if (row == null) break;
                switch (row.optString("role")) {
                    case "assistant": snapshot(run, first(text(row, "text"), "")); break;
                    case "tool":
                    case "tool_result": tool(run, row); break;
                    default: break;
                }
                break;
            case "error":
            case "done":
                finish(run);
                lastPhase = "error".equals(kind) ? Phase.FAILED : Phase.FINISHED;
                if (sessionId == null && "done".equals(kind)) unbound = true;
                if (!run.owned) needsSync = true;
                break;
            case "question":
            case "permission_denied":
                run.phase = Phase.DESKTOP_ACTION;
                break;
            case "turn_resumed":
                run.phase = Phase.RUNNING;
                break;
            default:
                break;
        }
        return true;
    }

    private static boolean transcript(String kind, JSONObject event) {
        switch (kind) {
            case "launch":
            case "session":
            case "local_task_prompt":
            case "delta":
            case "thinking":
            case "done":
            case "error":
                return true;
            case "message":
                JSONObject row = event.optJSONObject("data");
                if (row == null) return false;
                String role = row.optString("role");
                return "assistant".equals(role) || "tool".equals(role) || "tool_result".equals(role);
            default:
                return false;
        }
    }

    void delta(Run run, String text) {
        if (text.isEmpty()) return;
        run.phase = Phase.STREAMING;
        run.thinking = null;
        if (run.streaming == null) {
            run.streaming = appendLive(run, "assistant", "");
        }
        run.streaming.append(text);
    }

    void snapshot(Run run, String text) {
        run.phase = Phase.RUNNING;
        run.thinking = null;
        run.streaming = null;
        if (!text.isEmpty()) appendLive(run, "assistant", text);
    }

    void thinking(Run run, String text) {
        if (text.isEmpty()) return;
        run.phase = Phase.RUNNING;
        run.streaming = null;
        if (run.thinking == null) {
            run.thinking = appendLive(run, "thinking", "");
        }
        run.thinking.append(text);
    }

    private Line appendLive(Run run, String role, String text) {
        Line line = new Line(-1, role, text);
        line.turnKey = run.turnKey;
        addLive(line);
        return line;
    }

    private void addLive(Line line) {
        live.add(line);
        if (visibleLive != null) visibleLive.add(line);
    }

    void tool(Run run, JSONObject row) {
        String toolId = text(row, "toolCallId");
        String role = row.optString("role");
        String name = text(row, "text");
        if (row.optBoolean("patch") || "tool_result".equals(role)) {
            Line previous = toolId == null ? unkeyedTool(run, name) : run.tools.get(toolId);
            if (previous != null) {
                previous.updateTool(row);
                return;
            }
        }
        Line detail = Line.fromRow(-1, row);
        if (detail == null) return;
        run.phase = Phase.RUNNING;
        detail.turnKey = run.turnKey;
        run.thinking = null;
        run.streaming = null;
        addLive(detail);
        if (toolId != null && "tool".equals(role)) run.tools.put(toolId, detail);
    }

    private Line unkeyedTool(Run run, String name) {
        if (name == null) return null;
        Line match = null;
        for (int index = live.size() - 1; index >= run.start; index--) {
            Line candidate = live.get(index);
            if (!"tool".equals(candidate.role) || candidate.toolParts == null || candidate.toolId != null || !name.equals(candidate.detailName)
                    || candidate.toolParts.has("result")) continue;
            if (match != null) return null;
            match = candidate;
        }
        return match;
    }

    boolean installCachedLatest(JSONObject page) {
        if (loaded || active != null || page.optJSONArray("messages") == null) return false;
        installPage(page, null);
        if (!page.isNull("bridgeBefore")) {
            bridgeBefore = page.optLong("bridgeBefore");
            bridgeFloor = page.optLong("bridgeFloor");
        }
        cachedPreview = true;
        needsSync = true;
        return true;
    }

    boolean confirmLatestHistory(JSONObject page) {
        if (!loaded || historyRevision == null || !page.optBoolean("historyUnchanged")
                || !historyRevision.equals(text(page, "historyRevision"))) return false;
        if (active == null) cachedPreview = false;
        return true;
    }

    boolean discardCachedPreview() {
        if (!cachedPreview) return false;
        invalidatePages();
        history.clear();
        historyRevision = null;
        loaded = false;
        cachedPreview = false;
        olderBefore = null;
        bridgeBefore = null;
        scrollAnchor = null;
        observedModel = null;
        observedEffort = null;
        return true;
    }

    static final class SavedWindow {
        final ArrayList<JSONObject> messages;
        final Long before;
        final Long bridge;
        final long floor;
        final boolean byteLimit;
        final String revision;

        SavedWindow(ArrayList<JSONObject> messages, Long before, Long bridge, long floor, boolean byteLimit, String revision) {
            this.messages = messages;
            this.before = before;
            this.bridge = bridge;
            this.floor = floor;
            this.byteLimit = byteLimit;
            this.revision = revision;
        }
    }

    SavedWindow savedWindow() {
        ArrayList<JSONObject> rows = new ArrayList<>(history.size());
        for (Line line : history) rows.add(line.saved);
        return new SavedWindow(rows, olderBefore, bridgeBefore, bridgeFloor, historyByteBudget, historyRevision);
    }

    int installPage(JSONObject page, Long before) {
        historyByteBudget = page.optBoolean("byteLimitApplied");
        JSONArray messages = page.optJSONArray("messages");
        List<Line> received = readLines(messages);
        Long cursor = page.isNull("nextBefore") ? null : page.optLong("nextBefore");
        if (before != null) {
            if (cursor != null && cursor >= before) cursor = null;
            received.removeIf(line -> line.seq >= before);
            boolean bridging = before.equals(bridgeBefore);
            long first = history.isEmpty() ? Long.MAX_VALUE : history.get(0).seq;
            if (!bridging || !received.isEmpty() && received.get(0).seq < first) olderBefore = cursor;
            if (bridging) bridgeBefore = cursor != null && cursor > bridgeFloor ? cursor : null;
            int added = mergeSaved(received);
            reconcileSaved();
            return added;
        }
        if (active != null) return 0;
        historyRevision = text(page, "historyRevision");
        cachedPreview = false;
        if (messages != null) {
            for (int index = 0; index < messages.length(); index++) {
                JSONObject row = messages.optJSONObject(index);
                if (row != null && "assistant".equals(row.optString("role"))) {
                    observedModel = first(text(row, "model"), observedModel);
                    observedEffort = first(text(row, "effort"), observedEffort);
                }
            }
        }
        loaded = true;
        if (received.isEmpty()) {
            if (cursor == null && historyRevision != null) {
                history.clear();
                olderBefore = null;
                bridgeBefore = null;
                scrollAnchor = null;
                observedModel = null;
                observedEffort = null;
                invalidateEarlierPage();
            }
            return 0;
        }
        Long previousCursor = earlierCursor();
        if (history.isEmpty() || incompatiblePrompt(received)) {
            history.clear();
            bridgeBefore = null;
            olderBefore = cursor;
        } else if (cursor == null) {
            bridgeBefore = null;
            olderBefore = null;
        } else if (received.get(0).seq > lastHistorySeq() && cursor > lastHistorySeq()) {
            if (bridgeBefore == null) bridgeFloor = lastHistorySeq();
            bridgeBefore = cursor;
        } else {
            if (bridgeBefore != null && cursor < bridgeBefore) bridgeBefore = cursor > bridgeFloor ? cursor : null;
            if (received.get(0).seq <= history.get(0).seq) olderBefore = cursor;
        }
        if (!java.util.Objects.equals(previousCursor, earlierCursor())) invalidateEarlierPage();
        mergeSaved(received);
        reconcileSaved();
        return 0;
    }

    private boolean incompatiblePrompt(List<Line> received) {
        int previous = 0;
        for (Line row : received) {
            if (!"user".equals(row.role)) continue;
            while (previous < history.size() && history.get(previous).seq < row.seq) previous++;
            if (previous == history.size()) return false;
            Line cached = history.get(previous);
            if (cached.seq == row.seq && !matchingText(row, cached)) return true;
        }
        return false;
    }

    private int mergeSaved(List<Line> received) {
        if (received.isEmpty()) return 0;
        if (history.isEmpty() || received.get(0).seq > lastHistorySeq()) {
            history.addAll(received);
            return received.size();
        }
        if (received.get(received.size() - 1).seq < history.get(0).seq) {
            history.addAll(0, received);
            return received.size();
        }
        restoreDisclosure(received);
        ArrayList<Line> combined = new ArrayList<>(history.size() + received.size());
        int cached = 0;
        for (Line incoming : received) {
            while (cached < history.size() && history.get(cached).seq < incoming.seq) combined.add(history.get(cached++));
            if (cached < history.size() && history.get(cached).seq == incoming.seq) {
                Line original = history.get(cached++);
                if (original.saved.toString().equals(incoming.saved.toString())) incoming = original;
            }
            combined.add(incoming);
        }
        combined.addAll(history.subList(cached, history.size()));
        int added = combined.size() - history.size();
        history.clear();
        history.addAll(combined);
        return added;
    }

    private void reconcileSaved() {
        if (active != null || live.isEmpty()) return;
        if (reconciles(history) || (bridgeBefore == null && needsSync && containsLatestTurn(history))) {
            restoreLiveDisclosure(history);
            if (retainObservedActivity(history)) {
                live.clear();
                visibleLive = null;
                if (!cachedPreview && bridgeBefore == null) needsSync = false;
                return;
            }
        }
        visibleLive = new ArrayList<>();
        ArrayList<Line> details = new ArrayList<>();
        int next = 0;
        while (next < history.size() && history.get(next).seq <= liveAfter) next++;
        boolean matchedPrompt = false;
        for (Line observed : live) {
            if (observed.isDetail()) {
                details.add(observed);
                continue;
            }
            int match = findObservedAnchor(history, next, observed, matchedPrompt);
            if (match >= 0) {
                history.get(match).rememberActivity(details);
                next = match + 1;
            } else {
                visibleLive.addAll(details);
                visibleLive.add(observed);
            }
            if ("user".equals(observed.role)) matchedPrompt = match >= 0;
            details.clear();
        }
        visibleLive.addAll(details);
    }

    private boolean reconciles(List<Line> received) {
        int liveIndex = nextTextLine(0);
        long lastSaved = liveAfter;
        if (liveIndex == live.size()) {
            for (Line line : received) if (line.seq > lastSaved && line.isDetail()) return true;
            return false;
        }
        for (Line line : received) {
            if (line.seq <= lastSaved || line.isDetail()) continue;
            Line expected = live.get(liveIndex);
            if (matchingText(line, expected)) {
                liveIndex = nextTextLine(liveIndex + 1);
                if (liveIndex == live.size()) return true;
            }
        }
        return false;
    }

    private static boolean matchingText(Line saved, Line observed) {
        if (!saved.role.equals(observed.role)) return false;
        String text = observed.original();
        String savedText = saved.original();
        if (savedText.equals(text)) return true;
        if (!"assistant".equals(saved.role)) return false;
        String visible = observed.part(0, observed.displayLength(true));
        return !visible.isEmpty() && saved.part(0, saved.displayLength(false)).startsWith(visible);
    }

    private boolean retainObservedActivity(List<Line> received) {
        ArrayList<Line> activity = new ArrayList<>();
        long lastSaved = liveAfter;
        int next = 0;
        boolean matchedPrompt = false;
        while (next < received.size() && received.get(next).seq <= lastSaved) next++;
        for (Line observed : live) {
            if (observed.isDetail()) {
                activity.add(observed);
                continue;
            }
            int match = findObservedAnchor(received, next, observed, matchedPrompt);
            if (match < 0) {
                if (!activity.isEmpty()) return false;
            } else {
                received.get(match).rememberActivity(activity);
                next = match + 1;
            }
            if ("user".equals(observed.role)) matchedPrompt = match >= 0;
            activity.clear();
        }
        if (activity.isEmpty()) return true;
        int following = matchedPrompt ? firstAnswer(received, next) : -1;
        if (following < 0) return false;
        received.get(following).rememberActivity(activity);
        return true;
    }

    private int findObservedAnchor(List<Line> received, int next, Line observed, boolean matchedPrompt) {
        boolean withinTurn = matchedPrompt && "assistant".equals(observed.role);
        for (int index = next; index < received.size(); index++) {
            Line saved = received.get(index);
            if (withinTurn && "user".equals(saved.role)) break;
            if (matchingText(saved, observed)) return index;
        }
        return needsSync && withinTurn ? firstAnswer(received, next) : -1;
    }

    private static int firstAnswer(List<Line> received, int next) {
        for (int index = next; index < received.size(); index++) {
            String role = received.get(index).role;
            if ("assistant".equals(role)) return index;
            if ("user".equals(role)) break;
        }
        return -1;
    }

    private int nextTextLine(int index) {
        while (index < live.size() && live.get(index).isDetail()) index++;
        return index;
    }

    private void restoreDisclosure(List<Line> received) {
        HashMap<Long, Integer> previousRows = new HashMap<>();
        for (int index = 0; index < history.size(); index++) previousRows.put(history.get(index).seq, index);
        for (Line line : received) {
            Integer position = previousRows.get(line.seq);
            if (position == null) continue;
            Line previous = history.get(position);
            if (!previous.role.equals(line.role) || !Objects.equals(previous.detailName, line.detailName)) continue;
            line.expanded |= previous.expanded;
            if (!line.isDetail() && matchingText(line, previous)) {
                int start = position;
                while (start > 0 && history.get(start - 1).isDetail()) start--;
                line.rememberActivity(Line.mergeActivity(history.subList(start, position), previous.observedBefore));
            }
        }
    }

    private void restoreLiveDisclosure(List<Line> received) {
        if (live.stream().noneMatch(line -> line.expanded)) return;
        long lastSaved = liveAfter;
        int offset = 0;
        while (offset < received.size() && received.get(offset).seq <= lastSaved) offset++;
        for (Line previous : live) {
            for (int index = offset; index < received.size(); index++) {
                Line line = received.get(index);
                if (!previous.role.equals(line.role)) continue;
                if (previous.toolId != null) {
                    if (!previous.toolId.equals(line.toolId)) continue;
                } else if (!previous.original().equals(line.original())) continue;
                line.expanded |= previous.expanded;
                offset = index + 1;
                break;
            }
        }
    }

    boolean hasUnreconciledHistory() { return loaded && !live.isEmpty(); }

    private boolean containsLatestTurn(List<Line> received) {
        String submitted = null;
        boolean needAnswer = false;
        for (int index = live.size() - 1; index >= 0; index--) {
            Line line = live.get(index);
            if (line.isDetail()) continue;
            if ("user".equals(line.role)) {
                submitted = line.original();
                break;
            }
            needAnswer = true;
        }
        long lastSaved = liveAfter;
        boolean foundPrompt = submitted == null;
        for (Line line : received) {
            if (line.seq <= lastSaved) continue;
            if ("user".equals(line.role)) {
                foundPrompt = submitted == null || line.original().equals(submitted);
                if (foundPrompt && !needAnswer) return true;
            } else if (foundPrompt && "assistant".equals(line.role)) {
                return true;
            }
        }
        return false;
    }

    private static List<Line> readLines(JSONArray rows) {
        ArrayList<Line> lines = new ArrayList<>();
        if (rows == null) return lines;
        long newest = Long.MIN_VALUE;
        for (int index = 0; index < rows.length(); index++) {
            JSONObject row = rows.optJSONObject(index);
            if (row == null) continue;
            long seq = row.optLong("seq", Long.MIN_VALUE);
            if (seq <= newest) continue;
            Line line = Line.fromRow(seq, row);
            if (line == null) continue;
            line.saved = row;
            lines.add(line);
            newest = seq;
        }
        return lines;
    }

    static String text(JSONObject row, String field) {
        Object value = row.opt(field);
        return value instanceof String && !((String) value).isEmpty() ? (String) value : null;
    }

    static String first(String preferred, String fallback) { return preferred == null ? fallback : preferred; }

    static final class Run {
        String id;
        final String turnKey;
        final boolean owned;
        final int start;
        long lastEvent = Long.MIN_VALUE;
        Line streaming;
        Line thinking;
        final HashMap<String, Line> tools = new HashMap<>();
        boolean seen;
        boolean stopping;
        boolean awaitingAck;
        boolean stopRequested;
        boolean verifying;
        Phase phase = Phase.RUNNING;
        final ArrayList<JSONObject> early = new ArrayList<>();

        Run(String id, String prompt, int start) {
            this.id = id;
            turnKey = id + ":" + start;
            this.start = start;
            owned = prompt != null;
            awaitingAck = owned;
        }
    }

    static final class Line {
        final long seq;
        final String role;
        private JSONObject saved;
        private final String text;
        private StringBuilder buffer;
        private JSONObject toolParts;
        private String toolContent;
        String detailName;
        String toolId;
        String turnKey;
        int revision;
        boolean expanded;
        List<Line> observedBefore;
        private int displayRevision = -1;
        private boolean displayStreaming;
        private int displayEnd;

        Line(long seq, String role, String text) {
            this.seq = seq;
            this.role = role;
            this.text = text;
        }

        static Line fromRow(long seq, JSONObject row) {
            String role = row.optString("role");
            String text = Conversation.text(row, "text");
            if ("tool".equals(role) || "tool_result".equals(role)) {
                boolean standaloneResult = row.optBoolean("patch") && !row.isNull("result");
                Line detail = new Line(seq, standaloneResult ? "tool_result" : role, first(text, ""));
                detail.toolId = Conversation.text(row, "toolCallId");
                detail.detailName = "tool".equals(role) ? text : Conversation.text(row, "name");
                detail.toolParts = new JSONObject();
                detail.updateTool(row);
                return detail.toolParts.length() > 0 || text != null || detail.toolId != null ? detail : null;
            }
            if (text == null || !("user".equals(role) || "assistant".equals(role) || "thinking".equals(role))) return null;
            return new Line(seq, role, text);
        }

        boolean isDetail() { return !"user".equals(role) && !"assistant".equals(role); }

        void rememberActivity(List<Line> observed) {
            if (!observed.isEmpty() && observedBefore == null) observedBefore = new ArrayList<>(observed);
        }

        static List<Line> mergeActivity(List<Line> saved, List<Line> observed) {
            if (observed == null || observed.isEmpty()) return saved;
            if (saved.isEmpty()) return observed;
            ArrayList<Line> merged = new ArrayList<>(saved);
            boolean[] used = new boolean[saved.size()];
            for (Line detail : observed) {
                int match = -1;
                for (int index = 0; index < used.length; index++) {
                    if (!used[index] && saved.get(index).matchesActivity(detail)) {
                        match = index;
                        break;
                    }
                }
                if (match < 0) merged.add(detail);
                else {
                    Line canonical = saved.get(match);
                    if (canonical != detail) {
                        canonical.inheritActivityDetails(detail);
                        detail.expanded = false;
                    }
                    used[match] = true;
                }
            }
            return merged;
        }

        private boolean matchesActivity(Line observed) {
            if (toolParts == null || observed.toolParts == null) {
                return role.equals(observed.role) && original().equals(observed.original());
            }
            if (toolId != null && observed.toolId != null) return toolId.equals(observed.toolId);
            Object args = toolParts.opt("args");
            Object otherArgs = observed.toolParts.opt("args");
            String command = command(args);
            if (("exec_command".equals(detailName) || "exec_command".equals(observed.detailName))
                    && command != null && command.equals(command(otherArgs))) return true;
            return detailName != null && detailName.equals(observed.detailName)
                    && (args == null || otherArgs == null || args.toString().equals(otherArgs.toString()));
        }

        private static String command(Object args) {
            if (!(args instanceof JSONObject)) return null;
            JSONObject fields = (JSONObject) args;
            return first(Conversation.text(fields, "command"), Conversation.text(fields, "cmd"));
        }

        private void inheritActivityDetails(Line observed) {
            expanded |= observed.expanded;
            if (toolParts == null || observed.toolParts == null) return;
            for (String key : TOOL_FIELDS) {
                if (toolParts.isNull(key) && !observed.toolParts.isNull(key)) {
                    putToolPart(key, observed.toolParts.opt(key));
                    toolContent = null;
                    revision++;
                }
            }
        }

        void updateTool(JSONObject row) {
            for (String key : TOOL_FIELDS) {
                if (!row.isNull(key)) putToolPart(key, row.opt(key));
            }
            if ("tool_result".equals(row.optString("role")) && row.isNull("result")) {
                String result = Conversation.text(row, "text");
                if (result != null) putToolPart("result", result);
            }
            toolContent = null;
            revision++;
        }

        private void putToolPart(String key, Object value) {
            try {
                toolParts.put(key, value);
            } catch (JSONException invalid) {
                throw new IllegalArgumentException(invalid);
            }
        }

        void append(String delta) {
            if (buffer == null) buffer = new StringBuilder(text);
            buffer.append(delta);
            revision++;
        }

        String original() { return content().toString(); }

        int length() { return content().length(); }

        int displayLength(boolean streaming) {
            if (!"assistant".equals(role)) return length();
            if (displayRevision != revision || displayStreaming != streaming) {
                displayEnd = AssistantText.visibleEnd(content(), streaming);
                displayRevision = revision;
                displayStreaming = streaming;
            }
            return displayEnd;
        }

        boolean hasVisibleText() {
            CharSequence source = content();
            int end = displayLength(false);
            for (int index = 0; index < end; index++) {
                if (!Character.isWhitespace(source.charAt(index))) return true;
            }
            return false;
        }

        private CharSequence content() {
            if (toolParts != null && toolParts.length() > 0) {
                if (toolContent == null) {
                    try {
                        toolContent = toolParts.toString(2);
                    } catch (JSONException invalid) {
                        toolContent = toolParts.toString();
                    }
                }
                return toolContent;
            }
            return buffer == null ? text : buffer;
        }

        String part(int start, int end) {
            CharSequence source = content();
            if (start > 0 && start < source.length() && Character.isLowSurrogate(source.charAt(start))) start--;
            if (end < source.length() && Character.isLowSurrogate(source.charAt(end))) end--;
            return source.subSequence(start, end).toString();
        }

        String preview(boolean tail) {
            int length = displayLength(tail);
            return tail ? part(Math.max(0, length - PREVIEW_CHARS), length) : part(0, Math.min(length, PREVIEW_CHARS));
        }

        int markdownPageEnd(int start, int length, int limit) {
            return MarkdownContent.pageEnd(content(), start, length, limit);
        }

        String markdownPreview(boolean tail) {
            int length = displayLength(tail);
            return tail ? part(MarkdownContent.tailStart(content(), length, PREVIEW_CHARS), length)
                    : part(0, markdownPageEnd(0, length, PREVIEW_CHARS));
        }
    }
}

package io.ccgui.mobile.preview;

import java.util.Iterator;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class StartupProfileTest {
    private static final String RELAY_ORIGIN = "https://relay.example";
    private static final String WORKSPACE = "D:/Offline Tests/示例";
    private static final String WORKSPACE_NAME = "测试工作区";
    private static int checks;

    public static void main(String[] args) throws JSONException {
        keepsOnlyLanOriginAndRawToken();
        restoresHttpsWithoutToken();
        restoresSessionAndWaitsForServerHistory();
        restoresNewConversation();
        restoresWorkspace();
        rejectsInvalidProfiles();
        discardsInvalidDestinations();
        System.out.println("StartupProfile: " + checks + " checks passed");
    }

    private static void keepsOnlyLanOriginAndRawToken() throws JSONException {
        RemoteAddress address = RemoteAddress.fromInput("http://192.168.1.15:7316/preview?view=chat"
                + "&token=sample%2bkey%26value%3D%25%23&theme=dark#latest");
        String reconnectUrl = "http://192.168.1.15:7316/?token=sample%2bkey%26value%3D%25%23";
        String encoded = new StartupProfile(address, null).encode();
        JSONObject stored = new JSONObject(encoded);
        check(Integer.valueOf(1).equals(stored.opt("version")), "store numeric profile version 1");
        check(reconnectUrl.equals(stored.optString("address")), "store only the LAN origin and original encoded token");
        StartupProfile restored = restore(encoded);
        check(reconnectUrl.equals(restored.address.url()), "restore the LAN reconnect URL without changing the token");
        check(restored.destination == null, "restore an address without a destination");
    }

    private static void restoresHttpsWithoutToken() throws JSONException {
        RemoteAddress address = RemoteAddress.fromInput("HTTPS://Relay.Example:443/preview?theme=dark#latest");
        String encoded = new StartupProfile(address, null).encode();
        check(RELAY_ORIGIN.equals(new JSONObject(encoded).optString("address")), "store only the HTTPS origin");
        check(RELAY_ORIGIN.equals(restore(encoded).address.url()), "restore the tokenless HTTPS origin");
    }

    private static void restoresSessionAndWaitsForServerHistory() throws JSONException {
        Conversation previous = new Conversation("codex", WORKSPACE, "session-42", "标题 \"方案\"",
                "sample-provider", "sample-model", "high", "/home/example/workspace");
        previous.draft = "unsent draft text";
        String cachedText = "cached message text";
        previous.installPage(historyPage(cachedText), null);

        String encoded = encodeDestination(StartupProfile.Destination.forConversation(WORKSPACE_NAME, previous));
        JSONObject stored = new JSONObject(encoded).getJSONObject("destination");
        JSONObject expected = RemoteClient.object("workspace", WORKSPACE, "workspaceName", WORKSPACE_NAME,
                "engine", previous.engine, "sessionId", previous.sessionId, "title", previous.title,
                "provider", previous.provider, "model", previous.model, "effort", previous.effort,
                "remotePath", previous.remotePath);
        for (Iterator<String> fields = expected.keys(); fields.hasNext();) {
            String field = fields.next();
            check(expected.getString(field).equals(stored.opt(field)), "store destination field: " + field);
        }
        check(!encoded.contains(previous.draft), "omit the draft text from the profile");
        check(!encoded.contains(cachedText), "omit the cached history from the profile");

        Conversation restored = restoreDestination(encoded).toConversation();
        check(restored != null, "restore an existing conversation");
        check(WORKSPACE.equals(restored.workspace) && previous.engine.equals(restored.engine)
                && previous.sessionId.equals(restored.sessionId), "restore the existing conversation identity");
        check(previous.title.equals(restored.title), "restore the conversation title");
        check(previous.provider.equals(restored.provider) && previous.model.equals(restored.model)
                && previous.effort.equals(restored.effort), "restore the selected conversation settings");
        check(previous.remotePath.equals(restored.remotePath), "restore the remote history path");
        check(restored.draft.isEmpty() && restored.size() == 0, "restore without a draft or cached messages");
        check(!restored.canSend(), "block sending before the existing conversation loads server history");

        String serverText = "message returned by the server";
        restored.installPage(historyPage(serverText), null);
        check(restored.size() == 1 && serverText.equals(restored.get(0).original()), "load the server history");
        check(restored.canSend(), "allow sending after the existing conversation loads server history");
        restored.unbound = true;
        check(!restored.canSend(), "block sending from an unbound conversation even with history loaded");
    }

    private static void restoresNewConversation() {
        Conversation previous = new Conversation("claude", WORKSPACE, null, null, null, null, null, null);
        String encoded = encodeDestination(StartupProfile.Destination.forConversation(WORKSPACE_NAME, previous));
        Conversation restored = restoreDestination(encoded).toConversation();
        check(restored != null, "restore a new conversation even without a session ID");
        check(WORKSPACE.equals(restored.workspace) && "claude".equals(restored.engine)
                && restored.sessionId == null, "preserve the identity of a new conversation");
        check(restored.canSend(), "a new conversation does not need to load history before sending");
    }

    private static void restoresWorkspace() {
        String encoded = encodeDestination(StartupProfile.Destination.forWorkspace(WORKSPACE, WORKSPACE_NAME));
        check(restoreDestination(encoded).toConversation() == null, "restore a workspace without creating a conversation");
    }

    private static void rejectsInvalidProfiles() {
        String[] invalidProfiles = {
                null,
                "",
                "{",
                "[]",
                "{\"address\":\"https://relay.example\"}",
                "{\"version\":2,\"address\":\"https://relay.example\"}",
                "{\"version\":1}",
                "{\"version\":1,\"address\":\"file:///offline-profile\"}",
                "{\"version\":1,\"address\":\"http://192.168.1.15:7316/\"}"
        };
        for (String invalid : invalidProfiles) {
            check(StartupProfile.decode(invalid) == null, "reject invalid profile: " + invalid);
        }
    }

    private static void discardsInvalidDestinations() {
        Object[] invalidDestinations = {
                "workspace",
                RemoteClient.object("workspaceName", WORKSPACE_NAME, "engine", "codex", "sessionId", "session-42")
        };
        for (Object invalid : invalidDestinations) {
            String encoded = RemoteClient.object("version", 1, "address", RELAY_ORIGIN, "destination", invalid).toString();
            StartupProfile restored = restore(encoded);
            check(RELAY_ORIGIN.equals(restored.address.url()), "keep the address when the destination is invalid");
            check(restored.destination == null, "discard invalid destination: " + invalid);
        }
    }

    private static String encodeDestination(StartupProfile.Destination destination) {
        return new StartupProfile(RemoteAddress.fromInput(RELAY_ORIGIN), destination).encode();
    }

    private static StartupProfile restore(String encoded) {
        StartupProfile restored = StartupProfile.decode(encoded);
        check(restored != null && restored.address != null, "decode a valid profile with its address");
        return restored;
    }

    private static StartupProfile.Destination restoreDestination(String encoded) {
        StartupProfile.Destination destination = restore(encoded).destination;
        check(destination != null && WORKSPACE.equals(destination.workspace)
                && WORKSPACE_NAME.equals(destination.workspaceName), "restore the workspace path and name");
        return destination;
    }

    private static JSONObject historyPage(String text) {
        JSONObject message = RemoteClient.object("seq", 1, "role", "assistant", "text", text);
        return RemoteClient.object("messages", new JSONArray().put(message));
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        checks++;
    }
}

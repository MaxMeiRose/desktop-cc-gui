package io.ccgui.mobile.preview;

import org.json.JSONException;
import org.json.JSONObject;

final class StartupProfile {
    final RemoteAddress address;
    final Destination destination;
    final JSONObject composerSelections;
    final String cacheScope;

    StartupProfile(RemoteAddress address, Destination destination) {
        this(address, destination, null);
    }

    StartupProfile(RemoteAddress address, Destination destination, JSONObject composerSelections) {
        this(address, destination, composerSelections, null);
    }

    StartupProfile(RemoteAddress address, Destination destination, JSONObject composerSelections, String cacheScope) {
        this.address = address;
        this.destination = destination;
        this.composerSelections = composerSelections;
        this.cacheScope = cacheScope;
    }

    String encode() {
        return RemoteClient.object("version", 1, "address", address.reconnectUrl(),
                "destination", destination == null ? null : destination.encode(), "composerSelections", composerSelections,
                "cacheScope", cacheScope).toString();
    }

    static StartupProfile decode(String encoded) {
        if (encoded == null) return null;
        try {
            JSONObject record = new JSONObject(encoded);
            String address = value(record, "address");
            if (record.optInt("version", -1) != 1 || address == null) return null;
            return new StartupProfile(RemoteAddress.fromInput(address), Destination.decode(record.optJSONObject("destination")),
                    record.optJSONObject("composerSelections"), value(record, "cacheScope"));
        } catch (JSONException | RemoteAddress.Invalid invalid) {
            return null;
        }
    }

    private static String value(JSONObject record, String name) {
        String text = Conversation.text(record, name);
        return text == null || text.trim().isEmpty() ? null : text;
    }

    static final class Destination {
        final String workspace;
        final String workspaceName;
        private final String engine;
        private final String sessionId;
        private final String title;
        private final String provider;
        private final String model;
        private final String effort;
        private final String remotePath;

        private Destination(String workspace, String workspaceName, String engine, String sessionId, String title,
                            String provider, String model, String effort, String remotePath) {
            this.workspace = workspace;
            this.workspaceName = Conversation.first(workspaceName, workspace);
            this.engine = engine;
            this.sessionId = sessionId;
            this.title = title;
            this.provider = provider;
            this.model = model;
            this.effort = effort;
            this.remotePath = remotePath;
        }

        static Destination forWorkspace(String workspace, String workspaceName) {
            return new Destination(workspace, workspaceName, null, null, null, null, null, null, null);
        }

        static Destination forConversation(String workspaceName, Conversation conversation) {
            return new Destination(conversation.workspace, workspaceName, conversation.engine, conversation.sessionId,
                    conversation.title, conversation.provider, conversation.model, conversation.effort, conversation.remotePath);
        }

        boolean hasConversation() { return engine != null; }

        Conversation toConversation() {
            return hasConversation() ? new Conversation(engine, workspace, sessionId, title, provider, model, effort, remotePath) : null;
        }

        private JSONObject encode() {
            return RemoteClient.object("workspace", workspace, "workspaceName", workspaceName, "engine", engine,
                    "sessionId", sessionId, "title", title, "provider", provider, "model", model, "effort", effort, "remotePath", remotePath);
        }

        private static Destination decode(JSONObject record) {
            if (record == null) return null;
            String workspace = value(record, "workspace");
            String workspaceName = value(record, "workspaceName");
            String engine = value(record, "engine");
            String sessionId = value(record, "sessionId");
            if (workspace == null || (engine == null && !record.isNull("engine"))
                    || (!record.isNull("sessionId") && (engine == null || sessionId == null))) return null;
            if (engine == null) return forWorkspace(workspace, workspaceName);
            return new Destination(workspace, workspaceName, engine, sessionId, value(record, "title"), value(record, "provider"),
                    value(record, "model"), value(record, "effort"), value(record, "remotePath"));
        }
    }
}

package io.ccgui.mobile.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.net.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

import io.ccgui.mobile.preview.ComposerOptions.Field;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

public final class ComposerCatalogProtocolTest {
    private static final int WAIT_SECONDS = 5;
    private static final String ENGINE = "codex";
    private static final String WORKSPACE = "D:\\projects\\example";
    private static final String SESSION_ID = "original-session";
    private static final String CHANNEL_ID = "original-channel";
    private static final String MODEL = "gpt-5.4";
    private static final String UNKNOWN_CATALOG = "unknown command: get_mobile_composer_options";

    public static void main(String[] args) throws Exception {
        Host host = new Host();
        try (MockWebServer server = new MockWebServer()) {
            server.start(InetAddress.getByName("127.0.0.1"), 0);
            server.enqueue(new MockResponse().withWebSocketUpgrade(host));
            RemoteAddress address = RemoteAddress.fromInput(
                    "http://127.0.0.1:" + server.getPort() + "/preview?token=loopback");
            try (RemoteClient client = new RemoteClient(address, "ComposerCatalogProtocolTest", null, unused -> { },
                    host, new OkHttpClient.Builder().proxy(Proxy.NO_PROXY))) {
                client.connect();
                host.awaitReady();
                legacyCatalogPreservesSendTarget(client, host);
                hostErrorDoesNotFallBack(client, host);
            }
        }
        System.out.println("ComposerCatalogProtocolTest: 2 scenarios passed");
    }

    private static void legacyCatalogPreservesSendTarget(RemoteClient client, Host host) throws Exception {
        Conversation conversation = resumedConversation();
        CompletableFuture<CatalogResult> modelResult = rejectModern(client, host, conversation, Field.MODEL, UNKNOWN_CATALOG);
        JSONObject modelRequest = host.takeInvoke("list_engine_models");
        JSONObject modelArgs = modelRequest.getJSONObject("args");
        assertEquals("legacy model engine", ENGINE, modelArgs.getString("engine"));
        assertEquals("legacy model workspace", WORKSPACE, modelArgs.getString("workspace"));
        host.respond(modelRequest, true, new JSONObject("{\"models\":[{\"id\":\"gpt-5.4\",\"name\":\"GPT-5.4\","
                + "\"efforts\":[\"medium\",\"high\"]}]}"));
        ComposerOptions models = awaitOptions(modelResult);
        assertEquals(Collections.singletonList(MODEL), choiceIds(models, Field.MODEL, null));
        assertEquals("GPT-5.4", models.label(Field.MODEL, MODEL, null));
        assertEquals(Arrays.asList("medium", "high"), choiceIds(models, Field.EFFORT, MODEL));
        conversation.chooseOption(Field.MODEL, MODEL);

        JSONArray engines = new JSONArray("[{\"id\":\"claude\",\"permissions\":[\"acceptEdits\"]},"
                + "{\"id\":\"codex\",\"enabled\":true,\"supportsEffort\":true,\"permissions\":[\"manual\",\"auto\"]}]");
        ComposerOptions efforts = legacyCapabilities(client, host, conversation, Field.EFFORT, engines);
        assertTrue("legacy engine supports high effort", choiceIds(efforts, Field.EFFORT, MODEL).contains("high"));
        conversation.chooseOption(Field.EFFORT, "high");

        ComposerOptions permissions = legacyCapabilities(client, host, conversation, Field.PERMISSION, engines);
        assertEquals(Arrays.asList("manual", "auto"), choiceIds(permissions, Field.PERMISSION, MODEL));
        conversation.chooseOption(Field.PERMISSION, "manual");

        JSONObject send = conversation.sendArgs("run-1", "Continue this conversation");
        assertEquals("send engine", ENGINE, send.getString("engine"));
        assertEquals("send workspace", WORKSPACE, send.getString("workspacePath"));
        assertEquals("original session", SESSION_ID, send.getString("sessionId"));
        assertEquals("original channel", CHANNEL_ID, send.getString("providerId"));
        assertEquals("selected model", MODEL, send.getString("model"));
        assertEquals("selected effort", "high", send.getString("effort"));
        assertEquals("selected permission", "manual", send.getString("permission"));
        assertTrue("send marks mobile permission", send.getBoolean("mobileComposer"));
    }

    private static void hostErrorDoesNotFallBack(RemoteClient client, Host host) throws Exception {
        String serverError = "permission denied for this workspace";
        CatalogResult reply = rejectModern(client, host, resumedConversation(), Field.MODEL, serverError)
                .get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertNull("catalog on server error", reply.options);
        assertEquals("server error is preserved", serverError, reply.error);
        assertFalse("server error has a known result", reply.uncertain);
        assertNull("legacy request after server error", host.requests.poll(250, TimeUnit.MILLISECONDS));
    }

    private static Conversation resumedConversation() {
        return new Conversation(ENGINE, WORKSPACE, SESSION_ID, "Existing conversation", CHANNEL_ID, "gpt-5", "low", null);
    }

    private static CompletableFuture<CatalogResult> rejectModern(RemoteClient client, Host host, Conversation conversation,
                                                                  Field field, String error) throws Exception {
        CompletableFuture<CatalogResult> result = new CompletableFuture<>();
        ComposerOptions.request(client::invoke, conversation, field,
                (options, message, uncertain) -> result.complete(new CatalogResult(options, message, uncertain)));
        JSONObject request = host.takeInvoke("get_mobile_composer_options");
        JSONObject arguments = request.getJSONObject("args");
        assertEquals("catalog engine", ENGINE, arguments.getString("engine"));
        assertEquals("catalog workspace", WORKSPACE, arguments.getString("workspacePath"));
        assertEquals("catalog session", SESSION_ID, arguments.getString("sessionId"));
        assertEquals("catalog channel", CHANNEL_ID, arguments.getString("providerId"));
        assertEquals("catalog includes models", field == Field.MODEL, arguments.getBoolean("includeModels"));
        host.respond(request, false, error);
        return result;
    }

    private static ComposerOptions legacyCapabilities(RemoteClient client, Host host, Conversation conversation,
                                                       Field field, JSONArray engines) throws Exception {
        CompletableFuture<CatalogResult> result = rejectModern(client, host, conversation, field, UNKNOWN_CATALOG);
        JSONObject request = host.takeInvoke("list_engines");
        assertEquals("legacy capability arguments", 0, request.getJSONObject("args").length());
        host.respond(request, true, engines);
        return awaitOptions(result);
    }

    private static ComposerOptions awaitOptions(CompletableFuture<CatalogResult> result) throws Exception {
        CatalogResult reply = result.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertNull("catalog error", reply.error);
        assertFalse("catalog result is known", reply.uncertain);
        assertNotNull("catalog", reply.options);
        return reply.options;
    }

    private static List<String> choiceIds(ComposerOptions options, Field field, String model) {
        List<String> ids = new ArrayList<>();
        for (ComposerOptions.Choice choice : options.choices(field, model)) ids.add(choice.id);
        return ids;
    }

    private static final class Host extends WebSocketListener implements RemoteClient.Listener {
        final BlockingQueue<String> requests = new LinkedBlockingQueue<>();
        private final CompletableFuture<WebSocket> open = new CompletableFuture<>();
        private final CompletableFuture<Void> ready = new CompletableFuture<>();
        private WebSocket socket;

        void awaitReady() throws Exception {
            socket = open.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertTrue("send legacy hello", socket.send("{\"type\":\"hello\",\"version\":\"legacy\"}"));
            ready.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        JSONObject takeInvoke(String command) throws InterruptedException {
            String text = requests.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            assertNotNull("timed out waiting for " + command, text);
            JSONObject request = new JSONObject(text);
            assertEquals("request type", "invoke", request.getString("type"));
            assertEquals("request command", command, request.getString("cmd"));
            return request;
        }

        void respond(JSONObject request, boolean success, Object body) {
            JSONObject response = new JSONObject().put("type", "response").put("id", request.getLong("id"))
                    .put("ok", success).put(success ? "payload" : "error", body);
            assertTrue("send response to " + request.getString("cmd"), socket.send(response.toString()));
        }

        @Override public void onOpen(WebSocket connection, Response response) { open.complete(connection); }
        @Override public void onMessage(WebSocket connection, String text) { requests.add(text); }
        @Override public void status(RemoteClient.Status status, boolean gzip) {
            if (status == RemoteClient.Status.READY) ready.complete(null);
        }
        @Override public void events(JSONArray events) { }
        @Override public void resync() { }
    }

    private static final class CatalogResult {
        final ComposerOptions options;
        final String error;
        final boolean uncertain;

        CatalogResult(ComposerOptions options, String error, boolean uncertain) {
            this.options = options;
            this.error = error;
            this.uncertain = uncertain;
        }
    }
}

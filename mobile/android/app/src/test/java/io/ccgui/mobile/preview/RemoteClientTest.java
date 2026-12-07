package io.ccgui.mobile.preview;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import org.json.JSONArray;
import org.json.JSONObject;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.ByteString;

final class RemoteClientTest {
    private static final int WAIT_SECONDS = 5;
    private static final int MAX_DECODED_BYTES = 16 * 1024 * 1024;
    private static final String TOKEN = "loopback+token/&";
    private static final String GZIP_HELLO = "{\"type\":\"hello\",\"version\":\"test\",\"protocol\":2,\"encoding\":\"gzip\"}";
    private static final String JSON_HELLO = "{\"type\":\"hello\",\"version\":\"test\"}";
    private static final String EVENT_TEXT = "你好，移动预览 👋";
    private static final String EVENT_FRAME =
            "{\"type\":\"event\",\"name\":\"engine://event\",\"payload\":[{\"text\":\"" + EVENT_TEXT + "\"}]}";

    public static void main(String[] args) throws Exception {
        negotiatesGzipAndInvokes();
        acceptsLegacyHello();
        ignoresInvalidHostVersion();
        enforcesDecodedSizeLimit();
        rejectsMalformedUtf8();
        reconnectsWithoutGzipAfterInvalidFrame();
        System.out.println("RemoteClientTest: 6 scenarios passed");
    }

    private static void negotiatesGzipAndInvokes() throws Exception {
        ClientCallbacks callbacks = new ClientCallbacks();
        try (MockWebServer server = startServer(); RemoteClient client = newClient(server, callbacks)) {
            Peer peer = enqueuePeer(server);
            client.connect();
            WebSocket socket = awaitUpgrade(server, peer, true);
            check(socket.send(GZIP_HELLO), "send gzip hello");
            callbacks.awaitReady(true);
            equal("test", callbacks.version, "host version available before ready notification");
            byte[] eventBytes = EVENT_FRAME.getBytes(StandardCharsets.UTF_8);
            check(socket.send(gzip(eventBytes, eventBytes.length)), "send compressed binary event");
            assertEvent(callbacks);

            BlockingQueue<ReplyResult> replies = new LinkedBlockingQueue<>();
            client.invoke("test.echo", new JSONObject().put("text", EVENT_TEXT),
                    (value, error, unknown) -> replies.add(new ReplyResult(value, error, unknown)));
            JSONObject invoke = new JSONObject(await(peer.messages, "invoke text frame"));
            equal("invoke", invoke.getString("type"), "request frame type");
            equal("test.echo", invoke.getString("cmd"), "invoke command");
            equal(EVENT_TEXT, invoke.getJSONObject("args").getString("text"), "invoke argument");
            long id = invoke.getLong("id");
            check(id > 0, "positive invoke ID");

            String replyText = "收到 🌟";
            JSONObject response = new JSONObject().put("type", "response").put("id", id).put("ok", true)
                    .put("payload", new JSONObject().put("text", replyText));
            check(socket.send(response.toString()), "send JSON response");
            ReplyResult reply = await(replies, "invoke reply");
            equal(null, reply.error, "invoke server error");
            check(!reply.deliveryUnknown, "known invoke delivery");
            check(reply.value instanceof JSONObject, "invoke reply carries a JSON object");
            equal(replyText, ((JSONObject) reply.value).getString("text"), "invoke reply payload");
        }
    }

    private static void acceptsLegacyHello() throws Exception {
        ClientCallbacks callbacks = new ClientCallbacks();
        try (MockWebServer server = startServer(); RemoteClient client = newClient(server, callbacks)) {
            Peer peer = enqueuePeer(server);
            client.connect();
            WebSocket socket = awaitUpgrade(server, peer, true);
            check(socket.send(JSON_HELLO), "send legacy text hello without encoding");
            callbacks.awaitReady(false);
            check(socket.send(ByteString.encodeUtf8(EVENT_FRAME)), "send uncompressed binary JSON event");
            assertEvent(callbacks);
        }
    }

    private static void enforcesDecodedSizeLimit() throws IOException {
        byte[] bytes = new byte[MAX_DECODED_BYTES + 1];
        SplittableRandom random = new SplittableRandom(42);
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = (byte) (' ' + random.nextInt(95));
        }
        ByteString atLimit = gzip(bytes, MAX_DECODED_BYTES);
        check(atLimit.size() <= MAX_DECODED_BYTES, "16 MiB sample fits the compressed frame limit");
        String expected = new String(bytes, 0, MAX_DECODED_BYTES, StandardCharsets.US_ASCII);
        check(expected.equals(RemoteFrames.decode(atLimit, true)), "decode exactly 16 MiB without truncation");

        ByteString overLimit = gzip(bytes, bytes.length);
        check(overLimit.size() <= MAX_DECODED_BYTES, "16 MiB plus one byte sample fits the compressed frame limit");
        assertDecodeRejected(overLimit, true, "decoded frame larger than 16 MiB");
    }

    private static void ignoresInvalidHostVersion() throws Exception {
        ClientCallbacks callbacks = new ClientCallbacks();
        try (MockWebServer server = startServer(); RemoteClient client = newClient(server, callbacks)) {
            Peer peer = enqueuePeer(server);
            client.connect();
            WebSocket socket = awaitUpgrade(server, peer, true);
            check(socket.send("{\"type\":\"hello\",\"version\":\"https://example.com\"}"), "send hello with non-version text");
            callbacks.awaitReady(false);
            equal(null, callbacks.version, "settings does not display invalid host versions");
        }
    }

    private static void rejectsMalformedUtf8() throws IOException {
        byte[] malformed = {(byte) 0xc3, 0x28};
        assertDecodeRejected(ByteString.of(malformed), false, "invalid UTF-8 in plain binary JSON");
        assertDecodeRejected(gzip(malformed, malformed.length), true, "invalid UTF-8 after decompression");
    }

    private static void reconnectsWithoutGzipAfterInvalidFrame() throws Exception {
        ClientCallbacks callbacks = new ClientCallbacks();
        try (MockWebServer server = startServer(); RemoteClient client = newClient(server, callbacks)) {
            Peer first = enqueuePeer(server);
            Peer fallback = enqueuePeer(server);
            client.connect();
            WebSocket socket = awaitUpgrade(server, first, true);
            check(socket.send(GZIP_HELLO), "send gzip hello before fallback");
            callbacks.awaitReady(true);
            ByteString truncatedGzip = ByteString.of((byte) 0x1f, (byte) 0x8b);
            check(socket.send(truncatedGzip), "send truncated gzip frame");

            WebSocket reconnected = awaitUpgrade(server, fallback, false);
            check(reconnected.send(JSON_HELLO), "send JSON hello after reconnect");
            callbacks.awaitReady(false);
            check(reconnected.send(EVENT_FRAME), "send plain text event after reconnect");
            assertEvent(callbacks);
        }
    }

    private static MockWebServer startServer() throws IOException {
        MockWebServer server = new MockWebServer();
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        return server;
    }

    private static RemoteClient newClient(MockWebServer server, ClientCallbacks callbacks) {
        String lanLink = "http://127.0.0.1:" + server.getPort() + "/preview?token=loopback%2Btoken%2F%26&unused=1#chat";
        return new RemoteClient(RemoteAddress.fromInput(lanLink), "RemoteClientTest", null, unused -> { },
                callbacks, new OkHttpClient.Builder().proxy(Proxy.NO_PROXY));
    }

    private static Peer enqueuePeer(MockWebServer server) {
        Peer peer = new Peer();
        server.enqueue(new MockResponse().withWebSocketUpgrade(peer));
        return peer;
    }

    private static WebSocket awaitUpgrade(MockWebServer server, Peer peer, boolean offerGzip)
            throws InterruptedException {
        RecordedRequest request = server.takeRequest(WAIT_SECONDS, TimeUnit.SECONDS);
        check(request != null, "timed out waiting for WebSocket upgrade (offer gzip: " + offerGzip + ")");
        equal("GET", request.getMethod(), "WebSocket method");
        equal("websocket", request.getHeader("Upgrade"), "WebSocket upgrade header");
        HttpUrl url = request.getRequestUrl();
        check(url != null, "WebSocket request URL");
        equal("/ws", url.encodedPath(), "WebSocket path");
        equal("2", url.queryParameter("protocol"), "requested protocol");
        equal(TOKEN, url.queryParameter("token"), "decoded LAN token");
        equal(offerGzip ? "gzip" : null, url.queryParameter("encoding"), "requested encoding");
        equal(offerGzip ? 3 : 2, url.querySize(), "WebSocket query parameter count");
        return await(peer.sockets, "server WebSocket open");
    }

    private static void assertEvent(ClientCallbacks callbacks) throws InterruptedException {
        JSONArray events = await(callbacks.events, "engine event");
        equal(1, events.length(), "engine event count");
        equal(EVENT_TEXT, events.getJSONObject(0).getString("text"), "Chinese and emoji event text");
    }

    private static ByteString gzip(byte[] bytes, int length) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream stream = new GZIPOutputStream(buffer)) {
            stream.write(bytes, 0, length);
        }
        return ByteString.of(buffer.toByteArray());
    }

    private static void assertDecodeRejected(ByteString frame, boolean gzip, String label) {
        try {
            RemoteFrames.decode(frame, gzip);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Decoder accepted " + label);
    }

    private static <Value> Value await(BlockingQueue<Value> queue, String label) throws InterruptedException {
        Value value = queue.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        check(value != null, "timed out waiting for " + label);
        return value;
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static final class Peer extends WebSocketListener {
        final BlockingQueue<WebSocket> sockets = new LinkedBlockingQueue<>();
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

        @Override public void onOpen(WebSocket socket, Response response) { sockets.add(socket); }
        @Override public void onMessage(WebSocket socket, String text) { messages.add(text); }
    }

    private static final class ClientCallbacks implements RemoteClient.Listener {
        final BlockingQueue<Boolean> ready = new LinkedBlockingQueue<>();
        final BlockingQueue<JSONArray> events = new LinkedBlockingQueue<>();
        String version = "unseen";

        @Override public void status(RemoteClient.Status status, boolean gzip) {
            if (status == RemoteClient.Status.READY) ready.add(gzip);
        }

        @Override public void events(JSONArray batch) { events.add(batch); }
        @Override public void resync() { }
        @Override public void hostVersion(String version) { this.version = version; }

        void awaitReady(boolean gzip) throws InterruptedException {
            equal(gzip, await(ready, "client READY"), "negotiated gzip mode");
        }
    }

    private static final class ReplyResult {
        final Object value;
        final String error;
        final boolean deliveryUnknown;

        ReplyResult(Object value, String error, boolean deliveryUnknown) {
            this.value = value;
            this.error = error;
            this.deliveryUnknown = deliveryUnknown;
        }
    }
}

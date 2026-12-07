package io.ccgui.mobile.preview;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.json.JSONArray;

import okhttp3.Cookie;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

final class RemotePairingTest {
    private static final int WAIT_SECONDS = 8;
    private static final char[] PASSWORD = "android".toCharArray();
    private static final String LOOPBACK = "127.0.0.1";
    private static final String DEVICE_COOKIE = "ccgui_device=local-test-device";
    private static final String DEVICE_SET_COOKIE = DEVICE_COOKIE + "; Path=/; Secure; HttpOnly";
    private static final String PAIRING_FORM = "<form method=\"post\" action=\"/unlock\"><input name=\"key\"></form>";
    private static final String PAIRING_KEY = "local +&=key";
    private static final String PAIRING_CODE = "AB12CD34";
    private static final String REJECTED_CODE = "ZX98YU76";

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Usage: RemotePairingTest <localhost.p12>");
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(Paths.get(args[0]))) {
            keys.load(input, PASSWORD);
        }
        SSLSocketFactory serverTls = serverSocketFactory(keys);
        pairsOverHttps(serverTls, trustedClient(keys));
        automaticallyPairsOverHttps(serverTls, trustedClient(keys));
        rejectsWrongCodeWithoutRetry(serverTls, trustedClient(keys));
        connectsWithSavedApprovalWithoutPairing(serverTls, trustedClient(keys));
        failsWithoutSubmittingCode(serverTls, trustedClient(keys), forbiddenPage(PAIRING_FORM),
                RemoteClient.Status.AUTH_ERROR);
        failsWithoutSubmittingCode(serverTls, trustedClient(keys),
                forbiddenPage("<h1>Forbidden</h1>").setHeader("Set-Cookie", DEVICE_SET_COOKIE),
                RemoteClient.Status.AUTH_ERROR);
        failsWithoutSubmittingCode(serverTls, trustedClient(keys), new MockResponse().setResponseCode(503),
                RemoteClient.Status.RELAY_UNAVAILABLE);
        failsWithoutSubmittingCode(serverTls, trustedClient(keys), new MockResponse().setResponseCode(404),
                RemoteClient.Status.ENDPOINT_ERROR);
        rejectsUntrustedCertificate(serverTls);
        System.out.println("RemotePairingTest: HTTPS pairing, relay errors and untrusted certificate rejection passed");
    }

    private static SSLSocketFactory serverSocketFactory(KeyStore keys) throws GeneralSecurityException {
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, PASSWORD);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(factory.getKeyManagers(), null, null);
        return tls.getSocketFactory();
    }

    private static OkHttpClient.Builder trustedClient(KeyStore keys) throws GeneralSecurityException, IOException {
        KeyStore anchors = KeyStore.getInstance("PKCS12");
        anchors.load(null, null);
        for (String alias : Collections.list(keys.aliases())) {
            Certificate certificate = keys.getCertificate(alias);
            if (keys.isKeyEntry(alias) && certificate != null) anchors.setCertificateEntry(alias, certificate);
        }
        check(anchors.size() > 0, "test keystore must contain a server key and certificate");
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(anchors);
        X509TrustManager manager = (X509TrustManager) factory.getTrustManagers()[0];
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new X509TrustManager[] { manager }, null);
        return new OkHttpClient.Builder().sslSocketFactory(tls.getSocketFactory(), manager);
    }

    private static void pairsOverHttps(SSLSocketFactory serverTls, OkHttpClient.Builder builder) throws Exception {
        ClientLog log = new ClientLog();
        BlockingQueue<WebSocket> upgraded = new LinkedBlockingQueue<>();
        try (MockWebServer server = new MockWebServer()) {
            startServer(server, serverTls);
            server.enqueue(pairingForm());
            server.enqueue(waitingPage());
            server.enqueue(new MockResponse().setResponseCode(200).setBody("approved"));
            server.enqueue(webSocketUpgrade(upgraded));

            try (RemoteClient client = newClient(server, log, builder)) {
                client.connect();
                log.expectStatus(RemoteClient.Status.CONNECTING);
                RecordedRequest form = expectRootRequest(server, null);
                log.expectStatus(RemoteClient.Status.PAIR);
                assertSavedCookie(form.getRequestUrl(), await(log.cookies, "saved pairing cookie"));

                client.pair(PAIRING_KEY);
                log.expectStatus(RemoteClient.Status.CONNECTING);
                assertPairingKey(expectRequest(server, "POST", "/unlock", DEVICE_COOKIE), PAIRING_KEY);
                log.expectStatus(RemoteClient.Status.WAITING);
                expectRootRequest(server, DEVICE_COOKIE);

                log.expectStatus(RemoteClient.Status.CONNECTING);
                assertUpgrade(expectRequest(server, "GET", "/ws", DEVICE_COOKIE));
                expectReadyAfterHello(upgraded, log);
                equal(4, server.getRequestCount(), "number of manual pairing requests");
            }
        }
    }

    private static void automaticallyPairsOverHttps(SSLSocketFactory serverTls, OkHttpClient.Builder builder)
            throws Exception {
        ClientLog log = new ClientLog();
        BlockingQueue<WebSocket> upgraded = new LinkedBlockingQueue<>();
        try (MockWebServer server = new MockWebServer()) {
            startServer(server, serverTls);
            server.enqueue(pairingForm());
            server.enqueue(waitingPage());
            server.enqueue(waitingPage());
            server.enqueue(new MockResponse().setResponseCode(200).setBody("approved"));
            server.enqueue(webSocketUpgrade(upgraded));

            try (RemoteClient client = newClient(server, log, builder)) {
                client.connect(PAIRING_CODE);
                log.expectStatus(RemoteClient.Status.CONNECTING);
                RecordedRequest form = expectRootRequest(server, null);
                assertSavedCookie(form.getRequestUrl(), await(log.cookies, "saved pairing cookie"));
                assertPairingKey(expectRequest(server, "POST", "/unlock", DEVICE_COOKIE), PAIRING_CODE);
                log.expectStatus(RemoteClient.Status.WAITING);
                expectRootRequest(server, DEVICE_COOKIE);
                expectRootRequest(server, DEVICE_COOKIE);

                log.expectStatus(RemoteClient.Status.CONNECTING);
                assertUpgrade(expectRequest(server, "GET", "/ws", DEVICE_COOKIE));
                expectReadyAfterHello(upgraded, log);
                equal(null, server.takeRequest(250, TimeUnit.MILLISECONDS), "no request after automatic pairing");
            }
        }
    }

    private static void rejectsWrongCodeWithoutRetry(SSLSocketFactory serverTls, OkHttpClient.Builder builder)
            throws Exception {
        ClientLog log = new ClientLog();
        try (MockWebServer server = new MockWebServer()) {
            startServer(server, serverTls);
            server.enqueue(pairingForm());
            server.enqueue(forbiddenPage("<p>Incorrect code</p>" + PAIRING_FORM).setHeader("Set-Cookie", DEVICE_SET_COOKIE));

            try (RemoteClient client = newClient(server, log, builder)) {
                client.connect(REJECTED_CODE);
                log.expectStatus(RemoteClient.Status.CONNECTING);
                expectRootRequest(server, null);
                assertPairingKey(expectRequest(server, "POST", "/unlock", DEVICE_COOKIE), REJECTED_CODE);
                log.expectStatus(RemoteClient.Status.KEY_REJECTED);
                equal(null, server.takeRequest(3500, TimeUnit.MILLISECONDS), "no request after key rejection");
                equal(null, log.statuses.poll(), "no status change after key rejection");
            }
        }
    }

    private static void connectsWithSavedApprovalWithoutPairing(SSLSocketFactory serverTls, OkHttpClient.Builder builder)
            throws Exception {
        ClientLog log = new ClientLog();
        BlockingQueue<WebSocket> upgraded = new LinkedBlockingQueue<>();
        try (MockWebServer server = new MockWebServer()) {
            startServer(server, serverTls);
            server.enqueue(new MockResponse().setResponseCode(200).setBody("approved"));
            server.enqueue(webSocketUpgrade(upgraded));

            try (RemoteClient client = newClient(server, log, builder, DEVICE_SET_COOKIE)) {
                client.connect(PAIRING_CODE);
                log.expectStatus(RemoteClient.Status.CONNECTING);
                expectRootRequest(server, DEVICE_COOKIE);
                assertUpgrade(expectRequest(server, "GET", "/ws", DEVICE_COOKIE));
                expectReadyAfterHello(upgraded, log);
                equal(null, server.takeRequest(250, TimeUnit.MILLISECONDS), "no request after approved hello");
            }
        }
    }

    private static void failsWithoutSubmittingCode(SSLSocketFactory serverTls, OkHttpClient.Builder builder,
                                                   MockResponse response, RemoteClient.Status status) throws Exception {
        ClientLog log = new ClientLog();
        try (MockWebServer server = new MockWebServer()) {
            startServer(server, serverTls);
            server.enqueue(response);

            try (RemoteClient client = newClient(server, log, builder)) {
                client.connect(PAIRING_CODE);
                log.expectStatus(RemoteClient.Status.CONNECTING);
                expectRootRequest(server, null);
                log.expectStatus(status);
                equal(null, server.takeRequest(250, TimeUnit.MILLISECONDS), "no request after " + status);
            }
        }
    }

    private static void rejectsUntrustedCertificate(SSLSocketFactory serverTls) throws Exception {
        ClientLog log = new ClientLog();
        try (MockWebServer server = new MockWebServer()) {
            startServer(server, serverTls);
            server.enqueue(new MockResponse().setResponseCode(404));
            try (RemoteClient client = newClient(server, log, new OkHttpClient.Builder())) {
                client.connect();
                log.expectStatus(RemoteClient.Status.CONNECTING);
                log.expectStatus(RemoteClient.Status.TLS_ERROR);
                equal(0, server.getRequestCount(), "untrusted TLS must not send an HTTP request");
            }
        }
    }

    private static void startServer(MockWebServer server, SSLSocketFactory serverTls) throws IOException {
        server.useHttps(serverTls, false);
        server.start(InetAddress.getByName(LOOPBACK), 0);
    }

    private static RemoteClient newClient(MockWebServer server, ClientLog log, OkHttpClient.Builder builder) {
        return newClient(server, log, builder, null);
    }

    private static RemoteClient newClient(MockWebServer server, ClientLog log, OkHttpClient.Builder builder,
                                          String savedCookie) {
        RemoteAddress address = RemoteAddress.fromInput("https://" + LOOPBACK + ":" + server.getPort() + "/");
        return new RemoteClient(address, "RemotePairingTest", savedCookie, log.cookies::add, log, builder.proxy(Proxy.NO_PROXY));
    }

    private static MockResponse pairingForm() {
        return forbiddenPage(PAIRING_FORM).setHeader("Set-Cookie", DEVICE_SET_COOKIE);
    }

    private static MockResponse waitingPage() {
        return forbiddenPage("<meta http-equiv=\"refresh\" content=\"3\">");
    }

    private static MockResponse webSocketUpgrade(BlockingQueue<WebSocket> upgraded) {
        return new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket socket, Response response) { upgraded.add(socket); }
        });
    }

    private static void expectReadyAfterHello(BlockingQueue<WebSocket> upgraded, ClientLog log) throws InterruptedException {
        WebSocket socket = await(upgraded, "WebSocket upgrade");
        equal(null, log.statuses.poll(250, TimeUnit.MILLISECONDS), "no status change before hello");
        check(socket.send("{\"type\":\"hello\",\"version\":\"test\"}"), "send server hello");
        log.expectStatus(RemoteClient.Status.READY);
    }

    private static MockResponse forbiddenPage(String html) {
        return new MockResponse().setResponseCode(403).setHeader("Content-Type", "text/html; charset=utf-8").setBody(html);
    }

    private static RecordedRequest expectRootRequest(MockWebServer server, String cookie) throws InterruptedException {
        RecordedRequest request = expectRequest(server, "GET", "/", cookie);
        equal(null, request.getRequestUrl().encodedQuery(), "root request has no query");
        return request;
    }

    private static RecordedRequest expectRequest(MockWebServer server, String method, String path, String cookie)
            throws InterruptedException {
        RecordedRequest request = server.takeRequest(WAIT_SECONDS, TimeUnit.SECONDS);
        check(request != null, "timed out waiting for " + method + " " + path);
        equal(method, request.getMethod(), "request method");
        HttpUrl url = request.getRequestUrl();
        check(url != null && url.isHttps(), "request uses HTTPS");
        equal(path, url.encodedPath(), "request path");
        check(!url.queryParameterNames().contains("token"), "HTTPS pairing does not send a token");
        equal(cookie, request.getHeader("Cookie"), method + " " + path + " cookie");
        if ("GET".equals(method)) {
            equal(0L, request.getBodySize(), "GET request has no body");
            String headers = request.getHeaders().toString();
            check(!headers.contains(PAIRING_CODE) && !headers.contains(REJECTED_CODE), "GET headers omit the pairing code");
        }
        return request;
    }

    private static void assertUpgrade(RecordedRequest request) {
        HttpUrl url = request.getRequestUrl();
        equal("websocket", request.getHeader("Upgrade"), "WebSocket upgrade header");
        equal("2", url.queryParameter("protocol"), "WebSocket protocol");
        check(url.queryParameterNames().stream().allMatch(name -> "protocol".equals(name) || "encoding".equals(name)),
                "WebSocket request has only protocol negotiation parameters");
    }

    private static void assertSavedCookie(HttpUrl url, String saved) {
        Cookie cookie = Cookie.parse(url, saved);
        check(cookie != null, "parse saved device cookie");
        equal(DEVICE_COOKIE, cookie.name() + "=" + cookie.value(), "saved device cookie value");
        equal(url.host(), cookie.domain(), "saved device cookie host");
        equal("/", cookie.path(), "saved device cookie path");
        check(cookie.hostOnly() && cookie.httpOnly() && cookie.secure(), "saved cookie is host-only, HttpOnly and Secure");
    }

    private static void assertPairingKey(RecordedRequest request, String expectedKey) throws IOException {
        equal("application/x-www-form-urlencoded", request.getHeader("Content-Type"), "unlock form content type");
        String[] fields = request.getBody().readUtf8().split("&", -1);
        equal(1, fields.length, "unlock form field count");
        check(fields[0].startsWith("key="), "unlock form key field");
        equal(expectedKey, URLDecoder.decode(fields[0].substring("key=".length()), StandardCharsets.UTF_8.name()),
                "decoded pairing key");
    }

    private static <Value> Value await(BlockingQueue<Value> queue, String label) throws InterruptedException {
        Value value = queue.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        check(value != null, "timed out waiting for " + label);
        return value;
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static final class ClientLog implements RemoteClient.Listener {
        final BlockingQueue<RemoteClient.Status> statuses = new LinkedBlockingQueue<>();
        final BlockingQueue<String> cookies = new LinkedBlockingQueue<>();

        @Override public void status(RemoteClient.Status status, boolean gzip) { statuses.add(status); }
        @Override public void events(JSONArray events) { }
        @Override public void resync() { }

        void expectStatus(RemoteClient.Status status) throws InterruptedException {
            equal(status, await(statuses, "status " + status), "client status");
        }
    }
}

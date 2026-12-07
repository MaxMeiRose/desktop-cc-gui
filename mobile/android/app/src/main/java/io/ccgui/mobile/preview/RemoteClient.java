package io.ccgui.mobile.preview;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.net.ssl.SSLException;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

final class RemoteClient implements AutoCloseable {
    enum Status {
        CONNECTING, READY, PAIR, WAITING, KEY_REJECTED, AUTH_ERROR, NETWORK_ERROR, TLS_ERROR, PROTOCOL_ERROR,
        DNS_ERROR, HOST_UNREACHABLE, TIMEOUT, RELAY_UNAVAILABLE, ENDPOINT_ERROR
    }

    interface Listener {
        void status(Status status, boolean gzip);
        void events(JSONArray events);
        void resync();
        default void directoryChanged() { }
        default void hostVersion(String version) { }
    }

    interface Reply {
        void complete(Object value, String serverError, boolean deliveryUnknown);
    }

    private static final int PROTOCOL = 2;
    private static final int MAX_PENDING = 24;
    private static final int PAIR_PAGE_BYTES = 32 * 1024;
    private final ScheduledThreadPoolExecutor network = new ScheduledThreadPoolExecutor(1, job -> new Thread(job, "ccgui-session"));
    private final Map<Long, Pending> pending = new LinkedHashMap<>();
    private final Listener listener;
    private final HttpUrl origin;
    private final String token;
    private final boolean relay;
    private final String userAgent;
    private final OkHttpClient http;
    private final DeviceCookies cookies;
    private volatile boolean closed;
    private WebSocket socket;
    private ScheduledFuture<?> later;
    private ScheduledFuture<?> handshake;
    private Status state;
    private boolean greeted;
    private boolean everReady;
    private boolean gzip;
    private boolean jsonOnly;
    private String pendingPairingCode;
    private int attempts;
    private long requestId;

    RemoteClient(RemoteAddress address, String userAgent, String savedCookie, Consumer<String> remember, Listener listener) {
        this(address, userAgent, savedCookie, remember, listener, new OkHttpClient.Builder());
    }

    RemoteClient(RemoteAddress address, String userAgent, String savedCookie, Consumer<String> remember,
                 Listener listener, OkHttpClient.Builder builder) {
        this.origin = HttpUrl.get(address.origin());
        this.token = HttpUrl.get(address.url()).queryParameter("token");
        this.relay = address.usesRelay();
        this.userAgent = userAgent;
        this.listener = listener;
        network.setRemoveOnCancelPolicy(true);
        cookies = new DeviceCookies(origin, savedCookie, remember);
        http = builder.cookieJar(cookies).followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS).build();
    }

    void connect() {
        connect(null);
    }

    void connect(String pairingCode) {
        submit(() -> {
            pendingPairingCode = relay ? pairingCode : null;
            begin();
        });
    }

    void pair(String key) {
        submit(() -> {
            if (state != Status.PAIR && state != Status.KEY_REJECTED) return;
            submitPairingCode(key);
        });
    }

    private void submitPairingCode(String key) {
        if (closed) return;
        pendingPairingCode = null;
        setStatus(Status.CONNECTING);
        pairing(request("unlock").post(new FormBody.Builder().add("key", key).build()).build(), true);
    }

    void invoke(String command, JSONObject arguments, Reply reply) {
        submit(() -> {
            if (!greeted || socket == null || pending.size() >= MAX_PENDING) {
                reply.complete(null, null, false);
                return;
            }
            long id = ++requestId;
            JSONObject frame = object("type", "invoke", "id", id, "cmd", command, "args", arguments);
            if (!socket.send(frame.toString())) {
                reply.complete(null, null, false);
                return;
            }
            ScheduledFuture<?> timeout = network.schedule(() -> {
                Pending request = pending.remove(id);
                if (request != null) request.reply.complete(null, null, true);
            }, 65, TimeUnit.SECONDS);
            pending.put(id, new Pending(reply, timeout));
        });
    }

    private Request.Builder request(String path) {
        HttpUrl url = path.isEmpty() ? origin : origin.newBuilder().addPathSegment(path).build();
        return new Request.Builder().url(url).header("User-Agent", userAgent).header("Cache-Control", "no-cache");
    }

    private void begin() {
        cancelTimer();
        clearSocket();
        setStatus(Status.CONNECTING);
        if (relay) pairing(request("").build(), false);
        else openSocket();
    }

    private void openSocket() {
        setStatus(Status.CONNECTING);
        HttpUrl.Builder url = origin.newBuilder().addPathSegment("ws").addQueryParameter("protocol", "2");
        if (token != null) url.addQueryParameter("token", token);
        if (!jsonOnly) url.addQueryParameter("encoding", "gzip");
        socket = http.newWebSocket(request("ws").url(url.build()).build(), new SocketEvents());
        WebSocket connecting = socket;
        handshake = network.schedule(() -> {
            if (socket == connecting && !greeted) lost(connecting, 0, new SocketTimeoutException());
        }, 16, TimeUnit.SECONDS);
    }

    private void received(WebSocket source, String text, ByteString binary) {
        if (socket != source || closed) return;
        try {
            if (text != null && text.length() > RemoteFrames.MAX_BYTES) throw new IOException("Frame size limit exceeded");
            JSONObject message = new JSONObject(text != null ? text : RemoteFrames.decode(binary, gzip));
            String type = message.optString("type");
            if ("hello".equals(type) && !greeted) {
                if (handshake != null) handshake.cancel(false);
                pendingPairingCode = null;
                gzip = !jsonOnly && message.optInt("protocol") == PROTOCOL && "gzip".equals(message.optString("encoding"));
                greeted = true;
                attempts = 0;
                boolean reconnecting = everReady;
                everReady = true;
                Object version = message.opt("version");
                listener.hostVersion(version instanceof String && ((String) version).matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
                        ? (String) version : null);
                setStatus(Status.READY);
                if (reconnecting) listener.resync();
            } else if (greeted && "response".equals(type)) {
                Pending request = pending.remove(message.optLong("id", -1));
                if (request != null) {
                    request.timeout.cancel(false);
                    request.reply.complete(message.optBoolean("ok") ? message.opt("payload") : null,
                            message.optBoolean("ok") ? null : message.optString("error", ""), false);
                }
            } else if (greeted && "event".equals(type) && "engine://event".equals(message.optString("name"))) {
                JSONArray events = message.optJSONArray("payload");
                if (events != null) listener.events(events);
            } else if (greeted && "event".equals(type) && "sessions://changed".equals(message.optString("name"))) {
                listener.directoryChanged();
            } else if (greeted && "resync".equals(type)) {
                listener.resync();
            }
        } catch (IOException | JSONException error) {
            if (!jsonOnly && binary != null && RemoteFrames.isGzip(binary)) {
                jsonOnly = true;
                begin();
            } else {
                clearSocket();
                setStatus(Status.PROTOCOL_ERROR);
            }
        }
    }

    private void lost(WebSocket source, int code, Throwable error) {
        if (source != socket || closed) return;
        clearSocket();
        if (code == 401 || code == 403 || code == 4403) failConnection(Status.AUTH_ERROR);
        else failConnection(failureStatus(code, error));
    }

    private void failConnection(Status failure) {
        pendingPairingCode = null;
        setStatus(failure);
        if (everReady && (failure == Status.NETWORK_ERROR || failure == Status.RELAY_UNAVAILABLE
                || failure == Status.HOST_UNREACHABLE || failure == Status.DNS_ERROR || failure == Status.TIMEOUT) && attempts < 5) {
            later = network.schedule(this::begin, 1L << Math.min(attempts++, 3), TimeUnit.SECONDS);
        }
    }

    private Status failureStatus(int code, Throwable error) {
        if (error instanceof SSLException) return Status.TLS_ERROR;
        if (error instanceof UnknownHostException) return Status.DNS_ERROR;
        if (error instanceof InterruptedIOException) return Status.TIMEOUT;
        if (error instanceof ConnectException || error instanceof NoRouteToHostException) return Status.HOST_UNREACHABLE;
        if (relay && (code == 502 || code == 503 || code == 504)) return Status.RELAY_UNAVAILABLE;
        if ((code >= 200 && code < 400) || code == 404 || code == 405 || code == 426) return Status.ENDPOINT_ERROR;
        return Status.NETWORK_ERROR;
    }

    private void pairing(Request request, boolean submitted) {
        if (closed) return;
        try (Response response = http.newCall(request).execute()) {
            if (closed) return;
            if (response.isSuccessful() && !submitted) {
                openSocket();
                return;
            }
            if (response.code() == 403 && cookies.hasDevice()) {
                String html = response.peekBody(PAIR_PAGE_BYTES).string();
                if (html.contains("http-equiv=\"refresh\"")) {
                    pendingPairingCode = null;
                    setStatus(Status.WAITING);
                    later = network.schedule(() -> pairing(request("").build(), false), 3, TimeUnit.SECONDS);
                    return;
                }
                if (html.contains("<form method=\"post\" action=\"/unlock\">")) {
                    String code = pendingPairingCode;
                    pendingPairingCode = null;
                    if (!submitted && code != null) {
                        submit(() -> submitPairingCode(code));
                    } else {
                        setStatus(submitted ? Status.KEY_REJECTED : Status.PAIR);
                    }
                    return;
                }
            }
            int code = response.code();
            failConnection(code == 401 || code == 403 || response.isSuccessful() ? Status.AUTH_ERROR : failureStatus(code, null));
        } catch (IOException error) {
            if (closed) return;
            failConnection(failureStatus(0, error));
        }
    }

    private void setStatus(Status status) {
        if (closed || state == status) return;
        state = status;
        listener.status(status, status == Status.READY && gzip);
    }

    private void clearSocket() {
        WebSocket old = socket;
        socket = null;
        greeted = false;
        gzip = false;
        if (handshake != null) handshake.cancel(false);
        if (old != null) old.cancel();
        ArrayList<Pending> requests = new ArrayList<>(pending.values());
        pending.clear();
        for (Pending request : requests) {
            request.timeout.cancel(false);
            if (!closed) request.reply.complete(null, null, true);
        }
    }

    private void cancelTimer() {
        if (later != null) later.cancel(false);
    }

    private void submit(Runnable job) {
        if (closed) return;
        try { network.execute(() -> { if (!closed) job.run(); }); } catch (RejectedExecutionException stopped) { }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        http.dispatcher().cancelAll();
        network.execute(() -> {
            clearSocket();
            pendingPairingCode = null;
            cancelTimer();
            http.connectionPool().evictAll();
            http.dispatcher().executorService().shutdown();
            network.shutdown();
        });
    }

    private final class SocketEvents extends WebSocketListener {
        @Override public void onMessage(WebSocket source, String text) {
            receiveInOrder(() -> received(source, text, null));
        }

        @Override public void onMessage(WebSocket source, ByteString bytes) {
            receiveInOrder(() -> received(source, null, bytes));
        }

        private void receiveInOrder(Runnable decode) {
            if (closed) return;
            try {
                Future<?> decoded = network.submit(decode);
                decoded.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | RejectedExecutionException stopped) { }
        }

        @Override public void onClosing(WebSocket source, int code, String reason) {
            source.close(1000, null);
            submit(() -> lost(source, code, null));
        }

        @Override public void onFailure(WebSocket source, Throwable error, Response response) {
            int code = response == null ? 0 : response.code();
            submit(() -> lost(source, code, error));
        }
    }

    private static final class DeviceCookies implements CookieJar {
        private final HttpUrl origin;
        private final Consumer<String> save;
        private Cookie device;

        DeviceCookies(HttpUrl origin, String saved, Consumer<String> save) {
            this.origin = origin;
            this.save = save;
            Cookie parsed = saved == null ? null : Cookie.parse(origin, saved);
            if (isDevice(parsed)) device = parsed;
        }

        @Override public synchronized void saveFromResponse(HttpUrl url, List<Cookie> values) {
            if (!sameOrigin(url)) return;
            for (Cookie value : values) {
                if (isDevice(value) && !value.equals(device)) {
                    device = value;
                    save.accept(value.toString());
                }
            }
        }

        @Override public synchronized List<Cookie> loadForRequest(HttpUrl url) {
            if (sameOrigin(url) && hasDevice() && device.matches(url)) return Collections.singletonList(device);
            return Collections.emptyList();
        }

        synchronized boolean hasDevice() {
            return device != null && device.expiresAt() > System.currentTimeMillis();
        }

        private boolean sameOrigin(HttpUrl url) {
            return origin.isHttps() && url.isHttps() && origin.host().equals(url.host()) && origin.port() == url.port();
        }

        private boolean isDevice(Cookie cookie) {
            return origin.isHttps() && cookie != null && cookie.hostOnly() && cookie.httpOnly()
                    && origin.host().equals(cookie.domain()) && "/".equals(cookie.path()) && "ccgui_device".equals(cookie.name());
        }
    }

    private static final class Pending {
        final Reply reply;
        final ScheduledFuture<?> timeout;

        Pending(Reply reply, ScheduledFuture<?> timeout) {
            this.reply = reply;
            this.timeout = timeout;
        }
    }

    static JSONObject object(Object... entries) {
        JSONObject result = new JSONObject();
        try {
            for (int index = 0; index < entries.length; index += 2) result.put((String) entries[index], entries[index + 1]);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        return result;
    }
}

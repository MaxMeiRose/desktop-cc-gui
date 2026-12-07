package io.ccgui.mobile.preview;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.TreeMap;
import java.util.function.Function;

import javax.crypto.SecretKey;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class HistoryCache {
    static final int DEFAULT_LIMIT_MB = 64;
    static final int[] LIMITS_MB = {0, 16, 32, 64, 128, 256};
    private static final String PAGE = ".page";
    private static final String PENDING = ".pending";
    private static final int MAX_ENTRIES = 2048;
    private static final int MAX_PAGE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_RESTORE_ROWS = 2048;

    interface Key { SecretKey get() throws Exception; }

    private final Path directory;
    private final Key key;

    HistoryCache(Path directory, Key key) {
        this.directory = directory;
        this.key = key;
    }

    static String id(String scope, Conversation target, Long before) {
        return ids(scope, target).apply(before);
    }

    static Function<Long, String> ids(String scope, Conversation target) {
        String engine = target.engine;
        String session = target.sessionId;
        String remotePath = target.remotePath;
        return before -> new JSONArray(Arrays.asList("ccgui-history-v1", scope, engine, session, remotePath, before)).toString();
    }

    static long bytesForLimit(int megabytes) { return 1_000_000L * megabytes; }

    static int allowedLimit(int saved) {
        for (int megabytes : LIMITS_MB) if (megabytes == saved) return saved;
        return DEFAULT_LIMIT_MB;
    }

    JSONObject read(String id) throws Exception {
        JSONObject page = readDocument(id);
        return page != null && page.optJSONArray("messages") != null ? page : null;
    }

    JSONObject readWindow(Function<Long, String> ids) throws Exception {
        JSONObject latest = read(ids.apply(null));
        if (latest == null) return null;
        JSONArray first = latest.getJSONArray("messages");
        TreeMap<Long, JSONObject> messages = new TreeMap<>();
        collect(first, null, messages);
        int bytes = first.toString().getBytes(StandardCharsets.UTF_8).length;
        Long cursor = cursor(latest);
        int pages = 0;
        boolean budgeted = latest.optBoolean("byteLimitApplied");
        while (cursor != null && bytes < MAX_PAGE_BYTES && messages.size() < MAX_RESTORE_ROWS && ++pages <= 128) {
            JSONObject earlier = read(ids.apply(cursor));
            if (earlier == null) break;
            JSONArray rows = earlier.getJSONArray("messages");
            int size = rows.toString().getBytes(StandardCharsets.UTF_8).length;
            if (size + bytes > MAX_PAGE_BYTES || rows.length() + messages.size() > MAX_RESTORE_ROWS) break;
            Long previous = cursor(earlier);
            if (previous != null && previous >= cursor) break;
            collect(rows, cursor, messages);
            bytes += size;
            cursor = previous;
            budgeted |= earlier.optBoolean("byteLimitApplied");
        }
        return RemoteClient.object("messages", new JSONArray(messages.values()), "nextBefore", cursor,
                "byteLimitApplied", budgeted, "bridgeBefore", latest.opt("bridgeBefore"), "bridgeFloor", latest.opt("bridgeFloor"),
                "historyRevision", latest.opt("historyRevision"));
    }

    private static void collect(JSONArray rows, Long before, TreeMap<Long, JSONObject> messages) {
        for (int index = 0; index < rows.length(); index++) {
            JSONObject row = rows.optJSONObject(index);
            if (row == null) continue;
            long seq = row.optLong("seq", Long.MIN_VALUE);
            if (seq != Long.MIN_VALUE && (before == null || seq < before)) messages.putIfAbsent(seq, row);
        }
    }

    private static Long cursor(JSONObject page) { return page.isNull("nextBefore") ? null : page.optLong("nextBefore"); }

    void writeWindow(Function<Long, String> ids, Conversation.SavedWindow window, long limit) throws Exception {
        if (window.messages.isEmpty()) {
            if (window.revision != null) {
                writeDocument(ids.apply(null), RemoteClient.object("messages", new JSONArray(), "nextBefore", window.before,
                        "byteLimitApplied", window.byteLimit, "historyRevision", window.revision), limit);
            }
            return;
        }
        ArrayList<WindowPart> parts = new ArrayList<>();
        long remaining = Math.min(limit, 3L * MAX_PAGE_BYTES);
        int end = window.messages.size();
        while (end > 0 && remaining > 1024) {
            int first = end;
            long bytes = 512;
            while (first > 0 && end - first < MAX_RESTORE_ROWS) {
                JSONObject row = window.messages.get(first - 1);
                int size = row.toString().getBytes(StandardCharsets.UTF_8).length + 1;
                if (bytes + size > Math.min(MAX_PAGE_BYTES, remaining)) break;
                first--;
                bytes += size;
            }
            if (first == end) break;
            parts.add(new WindowPart(first, end, window.messages.get(first).getLong("seq")));
            end = first;
            remaining -= bytes;
        }
        for (int index = parts.size() - 1; index >= 0; index--) {
            WindowPart part = parts.get(index);
            Long key = null;
            if (index > 0) key = parts.get(index - 1).seq;
            Long before = window.before;
            if (part.first > 0) before = part.seq;
            JSONObject page = RemoteClient.object("messages", new JSONArray(window.messages.subList(part.first, part.end)),
                    "nextBefore", before, "byteLimitApplied", window.byteLimit);
            if (index == 0) {
                page.put("historyRevision", window.revision);
                if (window.bridge != null) {
                    page.put("bridgeBefore", window.bridge);
                    page.put("bridgeFloor", window.floor);
                }
            }
            write(ids.apply(key), page, limit);
        }
    }

    private static final class WindowPart {
        final int first;
        final int end;
        final long seq;

        WindowPart(int first, int end, long seq) {
            this.first = first;
            this.end = end;
            this.seq = seq;
        }
    }

    JSONObject readDocument(String id) throws Exception {
        Path source = file(id);
        try {
            if (Files.size(source) > MAX_PAGE_BYTES + 32) return null;
            SecretKey secret = key.get();
            JSONObject page;
            try {
                byte[] plain = EncryptedBytes.open(Files.readAllBytes(source), secret, purpose(id));
                page = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            } catch (GeneralSecurityException | JSONException invalid) {
                Files.deleteIfExists(source);
                return null;
            }
            Files.setLastModifiedTime(source, FileTime.fromMillis(System.currentTimeMillis()));
            return page;
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    void write(String id, JSONObject page, long limit) throws Exception {
        JSONArray messages = page.optJSONArray("messages");
        if (limit <= 0 || messages == null) return;
        Path destination = file(id);
        if (messages.length() == 0) {
            Files.deleteIfExists(destination);
            return;
        }
        writeDocument(id, page, limit);
    }

    void writeDocument(String id, JSONObject data, long limit) throws Exception {
        if (limit <= 0) return;
        Path destination = file(id);
        byte[] plain = data.toString().getBytes(StandardCharsets.UTF_8);
        if (plain.length > MAX_PAGE_BYTES || plain.length + 32L > limit) {
            Files.deleteIfExists(destination);
            return;
        }
        byte[] sealed = EncryptedBytes.seal(plain, key.get(), purpose(id));
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, "history-", PENDING);
        try {
            Files.write(temporary, sealed);
            trim(limit - sealed.length, MAX_ENTRIES - 1, destination, temporary);
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unavailable) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    long usage() throws IOException {
        long bytes = 0;
        for (Entry entry : entries(null, null)) bytes += entry.bytes;
        return bytes;
    }

    long trim(long limit) throws IOException { return trim(limit, MAX_ENTRIES, null, null); }

    private long trim(long limit, int count, Path replacing, Path temporary) throws IOException {
        ArrayList<Entry> entries = entries(replacing, temporary);
        entries.sort(Comparator.comparingLong(entry -> entry.accessed));
        long bytes = 0;
        for (Entry entry : entries) bytes += entry.bytes;
        int remaining = entries.size();
        for (Entry entry : entries) {
            if (!entry.pending && limit > 0 && bytes <= limit && remaining <= count) break;
            Files.deleteIfExists(entry.path);
            bytes -= entry.bytes;
            remaining--;
        }
        return bytes;
    }

    private ArrayList<Entry> entries(Path replacing, Path temporary) throws IOException {
        ArrayList<Entry> entries = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                if (file.equals(replacing) || file.equals(temporary)) continue;
                String name = file.getFileName().toString();
                boolean pending = name.endsWith(PENDING);
                if (!pending && !name.endsWith(PAGE)) continue;
                try {
                    BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                    if (attributes.isRegularFile()) entries.add(new Entry(file, attributes, pending));
                } catch (NoSuchFileException removed) {
                    continue;
                }
            }
        } catch (NoSuchFileException missing) {
            return entries;
        }
        return entries;
    }

    private static byte[] purpose(String id) { return id.getBytes(StandardCharsets.UTF_8); }

    private Path file(String id) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(purpose(id));
            return directory.resolve(Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + PAGE);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static final class Entry {
        final Path path;
        final long bytes;
        final long accessed;
        final boolean pending;

        Entry(Path path, BasicFileAttributes attributes, boolean pending) {
            this.path = path;
            this.bytes = attributes.size();
            this.accessed = pending ? Long.MIN_VALUE : attributes.lastModifiedTime().toMillis();
            this.pending = pending;
        }
    }
}

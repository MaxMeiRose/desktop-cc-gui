package io.ccgui.mobile.preview;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import okio.Buffer;
import okio.ByteString;

final class RemoteFrames {
    static final int MAX_BYTES = 16 * 1024 * 1024;

    private RemoteFrames() { }

    static boolean isGzip(ByteString bytes) {
        return bytes.size() >= 2 && (bytes.getByte(0) & 0xff) == 0x1f && (bytes.getByte(1) & 0xff) == 0x8b;
    }

    static String decode(ByteString bytes, boolean gzipEnabled) throws IOException {
        if (bytes.size() > MAX_BYTES) throw new IOException("Frame size limit exceeded");
        if (!isGzip(bytes)) return decoder().decode(bytes.asByteBuffer()).toString();
        if (!gzipEnabled) throw new IOException("Gzip was not negotiated");
        InputStream gzip = new GZIPInputStream(new Buffer().write(bytes).inputStream(), 8192);
        try (Reader reader = new InputStreamReader(new BoundedStream(gzip), decoder())) {
            StringBuilder text = new StringBuilder();
            char[] chunk = new char[8192];
            int count;
            while ((count = reader.read(chunk)) != -1) text.append(chunk, 0, count);
            return text.toString();
        }
    }

    private static CharsetDecoder decoder() {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
    }

    private static final class BoundedStream extends FilterInputStream {
        private int remaining = MAX_BYTES;

        BoundedStream(InputStream stream) { super(stream); }

        @Override public int read() throws IOException {
            int value = in.read();
            if (value != -1) count(1);
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            int read = in.read(bytes, offset, Math.min(length, remaining + 1));
            if (read > 0) count(read);
            return read;
        }

        private void count(int bytes) throws IOException {
            if (bytes > remaining) throw new IOException("Decoded frame size limit exceeded");
            remaining -= bytes;
        }
    }
}

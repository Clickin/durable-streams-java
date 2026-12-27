package io.github.clickin.server.spi;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** Read-only view of an async request body. The caller owns the bytes until its future completes. */
public final class ByteBufferInputStream extends InputStream {
    private final ByteBuffer data;

    private ByteBufferInputStream(ByteBuffer source) {
        data = source.asReadOnlyBuffer();
        source.position(source.limit());
    }

    /** Consumes the remaining range without copying. Empty buffers represent absent bodies. */
    public static ByteBufferInputStream wrap(ByteBuffer source) {
        return source == null || !source.hasRemaining() ? null : new ByteBufferInputStream(source);
    }

    /** Drain through a channel without an intermediate byte array. */
    public ByteBuffer drain() {
        ByteBuffer rest = data.slice();
        data.position(data.limit());
        return rest;
    }

    @Override
    public int available() {
        return data.remaining();
    }

    @Override
    public int read() {
        return data.hasRemaining() ? data.get() & 0xff : -1;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) return 0;
        if (!data.hasRemaining()) return -1;
        int count = Math.min(data.remaining(), length);
        data.get(bytes, offset, count);
        return count;
    }

    @Override
    public byte[] readAllBytes() {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        return bytes;
    }
}

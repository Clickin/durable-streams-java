package io.github.clickin.server.core;

import io.github.clickin.server.spi.StreamCodec;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Objects;

/**
 * Default codec for all non-JSON content types.
 *
 * <p>Offsets are byte positions in a segmented buffer.
 */
public final class ByteStreamCodec implements StreamCodec {

    public static final ByteStreamCodec INSTANCE = new ByteStreamCodec();

    private ByteStreamCodec() {}

    @Override
    public String contentType() {
        // Used as a fallback, not by exact matching.
        return "*/*";
    }

    @Override
    public State createEmpty() {
        return new StateImpl();
    }

    @Override
    public void applyInitial(State state, InputStream body) throws Exception {
        Objects.requireNonNull(state, "state");
        if (body != null) ((StateImpl) state).write(body);
    }

    @Override
    public void append(State state, InputStream body) throws Exception {
        Objects.requireNonNull(state, "state");
        if (body == null || !((StateImpl) state).write(body)) throw new IllegalArgumentException("empty body");
    }

    @Override
    public ReadChunk read(State state, long start, int limit) {
        Objects.requireNonNull(state, "state");
        return ((StateImpl) state).read(start, limit);
    }

    @Override
    public long size(State state) {
        return ((StateImpl) state).size();
    }

    private static final class StateImpl implements StreamCodec.State {
        private static final int FIRST_SIZE = 256;
        private static final int SEGMENT_SIZE = 8192;
        private final ArrayList<byte[]> segments = new ArrayList<>();
        private long size;

        private static int segmentOffset(long position) {
            return position < FIRST_SIZE ? (int) position : (int) ((position - FIRST_SIZE) % SEGMENT_SIZE);
        }

        synchronized long size() {
            return size;
        }

        synchronized boolean write(InputStream body) throws IOException {
            int originalCount = segments.size();
            long end = size;
            try {
                while (true) {
                    int offset = segmentOffset(end);
                    byte[] segment = offset == 0 ? new byte[end == 0 ? FIRST_SIZE : SEGMENT_SIZE]
                            : segments.get(segments.size() - 1);
                    int n = body.read(segment, offset, segment.length - offset);
                    if (n < 0) break;
                    if (n == 0) continue;
                    if (offset == 0) segments.add(segment);
                    end += n;
                }
            } catch (IOException | RuntimeException | Error e) {
                // The old tail's unused bytes stay invisible until overwritten by a successful write.
                segments.subList(originalCount, segments.size()).clear();
                throw e;
            }
            if (end == size) return false;
            size = end;
            return true;
        }

        synchronized ReadChunk read(long start, int limit) {
            long from = Math.min(size, Math.max(0, start));
            int length = (int) Math.min(size - from, Math.max(0, limit));
            byte[] snapshot = new byte[length];
            int index = from < FIRST_SIZE ? 0 : 1 + (int) ((from - FIRST_SIZE) / SEGMENT_SIZE);
            int offset = segmentOffset(from);
            int copied = 0;
            while (copied < length) {
                byte[] segment = segments.get(index++);
                int n = Math.min(segment.length - offset, length - copied);
                System.arraycopy(segment, offset, snapshot, copied, n);
                copied += n;
                offset = 0;
            }
            return new ReadChunk(snapshot, from + length, from + length == size);
        }
    }
}

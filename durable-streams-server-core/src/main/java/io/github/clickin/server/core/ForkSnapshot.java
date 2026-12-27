package io.github.clickin.server.core;

import io.github.clickin.core.Offset;
import io.github.clickin.json.spi.JsonCodec;
import io.github.clickin.json.spi.JsonException;
import io.github.clickin.server.core.ForkMetadata.Origin;
import io.github.clickin.server.spi.ReadOutcome;
import io.github.clickin.server.spi.StreamStore;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.ServiceLoader;

final class ForkSnapshot {
    private ForkSnapshot() {}

    static InputStream materialize(StreamStore store, Origin origin, long tail, String type, byte[] initial) throws Exception {
        if ("application/json".equals(DurableStreamsHandler.normalizeContentType(type))) {
            return json(store, origin, tail, initial);
        }
        long end = origin.offset() + origin.subOffset();
        if (end == 0 && initial.length == 0) return null;
        return new SequenceInputStream(new BinaryPrefix(store, origin, end), new ByteArrayInputStream(initial));
    }

    private static final class BinaryPrefix extends InputStream {
        private final StreamStore store;
        private final Origin origin;
        private final long end;
        private long position;
        private ByteArrayInputStream chunk = new ByteArrayInputStream(new byte[0]);

        BinaryPrefix(StreamStore store, Origin origin, long end) {
            this.store = store;
            this.origin = origin;
            this.end = end;
        }

        @Override
        public int read() throws IOException {
            refill();
            return chunk.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            refill();
            return chunk.read(buffer, offset, length);
        }

        private void refill() throws IOException {
            if (chunk.available() != 0 || position == end) return;
            int limit = (int) Math.min(end - position, 1024 * 1024);
            ReadOutcome result;
            try {
                result = ForkSnapshot.read(store, origin, position, limit);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Cannot read fork source", e);
            }
            byte[] bytes = result.body();
            if (result.fileRegion().isPresent()) {
                var region = result.fileRegion().get();
                if (region.length() > limit) throw new IOException("Unexpected fork region size");
                try (InputStream in = Files.newInputStream(region.path())) {
                    in.skipNBytes(region.position());
                    bytes = in.readNBytes(region.length());
                }
            }
            if (bytes.length > limit || bytes.length != LexiLong.decode(result.nextOffset().value()) - position) {
                throw new EOFException("Incomplete fork prefix");
            }
            chunk = new ByteArrayInputStream(bytes);
            position += bytes.length;
        }
    }

    private static InputStream json(StreamStore store, Origin origin, long tail, byte[] initial) throws Exception {
        JsonCodec codec = ServiceLoader.load(JsonCodec.class).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("JSON fork requires a JSON codec"));
        var messages = new ArrayList<>();
        long position = 0;
        long remaining = origin.subOffset();
        while (position < origin.offset() || remaining > 0) {
            // File offsets count NDJSON bytes, while read limits and sub-offsets count messages.
            boolean prefix = position < origin.offset();
            int limit = (int) Math.min(1024, prefix ? origin.offset() - position : remaining);
            ReadOutcome chunk = read(store, origin, position, limit);
            while (LexiLong.decode(chunk.nextOffset().value()) > (prefix ? origin.offset() : tail)) {
                if (limit == 1) throw new Forks.Rejected(400);
                limit /= 2;
                chunk = read(store, origin, position, limit);
            }
            var batch = codec.readList(chunk.body(), Object.class);
            if (batch.isEmpty()) throw new Forks.Rejected(400);
            messages.addAll(batch);
            if (!prefix) remaining -= batch.size();
            position = LexiLong.decode(chunk.nextOffset().value());
        }
        if (initial.length > 0) {
            try {
                if (codec.isJsonArray(initial)) messages.addAll(codec.readList(initial, Object.class));
                else messages.add(codec.readValue(initial, Object.class));
            } catch (JsonException e) {
                throw new IllegalArgumentException("invalid json", e);
            }
        }
        return new ByteArrayInputStream(codec.writeBytes(messages));
    }

    private static ReadOutcome read(StreamStore store, Origin origin, long position, int limit) throws Exception {
        ReadOutcome chunk = store.read(origin.source(), new Offset(LexiLong.encode(position)), limit);
        if (chunk.status() != ReadOutcome.Status.OK) throw new Forks.Rejected(404);
        if (LexiLong.decode(chunk.nextOffset().value()) <= position) throw new Forks.Rejected(400);
        return chunk;
    }
}

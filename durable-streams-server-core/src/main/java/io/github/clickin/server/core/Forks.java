package io.github.clickin.server.core;

import io.github.clickin.core.Headers;
import io.github.clickin.core.Protocol;
import io.github.clickin.server.core.ForkMetadata.Origin;
import io.github.clickin.server.spi.CreateOutcome;
import io.github.clickin.server.spi.StreamConfig;
import io.github.clickin.server.spi.StreamMetadata;
import io.github.clickin.server.spi.StreamStore;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;

import static io.github.clickin.server.core.DurableStreamsHandler.normalizeContentType;

final class Forks {
    private final StreamStore store;
    private final ForkMetadata links;

    Forks(StreamStore store) {
        this(store, new ForkMetadata(null));
    }

    Forks(StreamStore store, ForkMetadata links) {
        this.store = store;
        this.links = links;
    }

    static final class Rejected extends IOException {
        final int status;

        Rejected(int status) {
            this.status = status;
        }
    }

    CreateOutcome create(ServerRequest request, URI url, StreamConfig requested, InputStream body) throws Exception {
        String path = Headers.firstValue(request.headers(), "Stream-Forked-From").orElse(null);
        String offset = Headers.firstValue(request.headers(), "Stream-Fork-Offset").orElse(null);
        String sub = Headers.firstValue(request.headers(), "Stream-Fork-Sub-Offset").orElse(null);
        if (path == null) {
            if (offset != null || sub != null) throw new Rejected(400);
            // Keep ordinary uploads out of the lineage lock, but serialize competing PUTs for the same target.
            synchronized (links.createLock(url)) {
                if (gone(url) || links.origin(url) != null) throw new Rejected(409);
                return store.create(url, requested, body);
            }
        }

        URI sourcePath = URI.create(path);
        if (!path.startsWith("/") || path.startsWith("//") || sourcePath.getRawQuery() != null
                || sourcePath.getRawFragment() != null) throw new Rejected(400);
        URI source = DurableStreamsHandler.stripQuery(url.resolve(sourcePath));
        if (source.equals(url)) throw new Rejected(409);
        long subOffset = parseSubOffset(sub);
        if (offset == null && subOffset > 0) throw new Rejected(400);
        Long anchor = offset == null ? null : decodeAnchor(offset);
        byte[] initial = body == null ? new byte[0] : body.readAllBytes();
        synchronized (links.createLock(url)) {
            return fork(request, url, requested, source, anchor, subOffset, initial);
        }
    }

    private CreateOutcome fork(ServerRequest request, URI url, StreamConfig requested, URI source,
                               Long anchor, long subOffset, byte[] initial) throws Exception {
        synchronized (links) {
            if (gone(url) || gone(source)) throw new Rejected(409);
            StreamMetadata parent = store.head(source).orElseThrow(() -> new Rejected(404));
            StreamConfig config = inherit(request, requested, parent.config());
            long tail = LexiLong.decode(parent.nextOffset().value());
            if (store.head(url).isPresent()) {
                Origin existing = links.origin(url);
                if (existing == null || !existing.source().equals(source) || existing.subOffset() != subOffset
                        || (anchor != null && existing.offset() != anchor)) throw new Rejected(409);
                return store.create(url, config, null);
            }

            long offset = anchor == null ? tail : anchor;
            if (offset > tail || subOffset > tail - offset) throw new Rejected(400);
            Origin origin = new Origin(source, offset, subOffset);
            // Persist the link first. After a crash, a missing target is collected like an expired fork.
            links.add(url, origin);
            try {
                links.save();
                CreateOutcome result = store instanceof BlockingFileStreamStore files
                        ? files.createFork(url, config, origin, parent, initial)
                        : store.create(url, config, ForkSnapshot.materialize(store, origin, tail, config.contentType(), initial));
                if (result.status() != CreateOutcome.Status.CREATED) throw new Rejected(409);
                return result;
            } catch (Exception failure) {
                links.remove(url);
                try {
                    links.save();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }
    }

    private static StreamConfig inherit(ServerRequest request, StreamConfig requested, StreamConfig source) throws Rejected {
        String type = Headers.firstValue(request.headers(), Protocol.H_CONTENT_TYPE).orElse(source.contentType());
        if (!normalizeContentType(type).equals(normalizeContentType(source.contentType()))) throw new Rejected(409);
        StreamConfig expiry = requested.ttlSeconds().isPresent() || requested.expiresAt().isPresent() ? requested : source;
        return new StreamConfig(type, expiry.ttlSeconds().orElse(null), expiry.expiresAt().orElse(null), requested.closed());
    }

    private static long parseSubOffset(String raw) throws Rejected {
        if (raw == null) return 0;
        try {
            long value = Long.parseLong(raw);
            if (value < 0 || !Long.toString(value).equals(raw)) throw new Rejected(400);
            return value;
        } catch (NumberFormatException e) {
            throw new Rejected(400);
        }
    }

    private static long decodeAnchor(String offset) throws Rejected {
        if ("0000000000000000_0000000000000000".equals(offset)) return 0;
        try {
            long anchor = LexiLong.decode(offset);
            if (anchor < 0 || !offset.equals(LexiLong.encode(anchor))) throw new Rejected(400);
            return anchor;
        } catch (IllegalArgumentException e) {
            throw new Rejected(400);
        }
    }

    boolean delete(URI url) throws Exception {
        synchronized (links) {
            boolean deleted = store.delete(url);
            if (links.related(url)) collect(url);
            return deleted;
        }
    }

    boolean gone(URI url) throws Exception {
        if (!links.related(url) || store.head(url).isPresent()) return false;
        synchronized (links) {
            if (store.head(url).isPresent()) return false;
            collect(url);
            return !links.children(url).isEmpty();
        }
    }

    // A deleted stream is a tombstone only while a live descendant still needs its name.
    private void collect(URI missing) throws Exception {
        var expired = new ArrayList<URI>();
        expired.add(missing);
        for (int i = 0; i < expired.size(); i++) {
            for (URI child : links.children(expired.get(i))) {
                if (store.head(child).isEmpty()) expired.add(child);
            }
        }
        boolean changed = false;
        for (int i = expired.size() - 1; i >= 0; i--) {
            URI url = expired.get(i);
            while (links.children(url).isEmpty() && links.origin(url) != null) {
                URI parent = links.origin(url).source();
                links.remove(url);
                changed = true;
                if (store.head(parent).isPresent()) break;
                url = parent;
            }
        }
        if (changed) links.save();
    }
}

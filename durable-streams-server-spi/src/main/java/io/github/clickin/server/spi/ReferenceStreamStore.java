package io.github.clickin.server.spi;

import io.github.clickin.core.Offset;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public final class ReferenceStreamStore implements StreamStore {
    private static final int DEFAULT_MAX_BYTES = 64 * 1024;
    private static final int DEFAULT_MAX_MESSAGES = 1024;

    private final OffsetGenerator offsetGenerator;
    private final StreamCodecRegistry codecRegistry;
    private final Clock clock;
    private final Map<URI, StreamState> streams = new ConcurrentHashMap<>();
    @SuppressWarnings("unused")
    public ReferenceStreamStore(OffsetGenerator offsetGenerator) {
        this(offsetGenerator, defaultRegistry(), Clock.systemUTC());
    }
    @SuppressWarnings("unused")
    public ReferenceStreamStore(OffsetGenerator offsetGenerator, StreamCodecRegistry codecRegistry) {
        this(offsetGenerator, codecRegistry, Clock.systemUTC());
    }

    public ReferenceStreamStore(OffsetGenerator offsetGenerator, StreamCodecRegistry codecRegistry, Clock clock) {
        this.offsetGenerator = Objects.requireNonNull(offsetGenerator, "offsetGenerator");
        this.codecRegistry = Objects.requireNonNull(codecRegistry, "codecRegistry");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public CreateOutcome create(URI url, StreamConfig config, InputStream initialBody) throws Exception {
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(config, "config");

        Instant now = clock.instant();
        StreamState existing = streams.get(url);
        if (existing != null && !existing.isExpired(now)) return existing.existing(config, now);

        // Publish only after the initial body has been validated and applied.
        StreamState fresh = StreamState.createNew(config, codecRegistry, offsetGenerator, clock, now);
        if (initialBody != null) {
            fresh.codec.applyInitial(fresh.state, initialBody);
            fresh.nextOffset = offsetGenerator.next(fresh.nextOffset, fresh.codec.size(fresh.state));
        }
        StreamState selected = streams.compute(url, (u, old) -> old == null || old.isExpired(now) ? fresh : old);
        if (selected != fresh) return selected.existing(config, now);
        return new CreateOutcome(CreateOutcome.Status.CREATED, fresh.snapshotMeta(now), fresh.nextOffset);
    }

    @Override
    public AppendOutcome append(URI url, String contentType, String streamSeq, InputStream body) throws Exception {
        return append(url, contentType, streamSeq, body, false);
    }

    @Override
    public AppendOutcome append(URI url, String contentType, String streamSeq, InputStream body, boolean close) throws Exception {
        StreamState s = streams.get(url);
        if (s == null) return new AppendOutcome(AppendOutcome.Status.NOT_FOUND, null, "stream not found");
        Instant now = clock.instant();
        if (s.isExpired(now)) {
            streams.remove(url, s);
            return new AppendOutcome(AppendOutcome.Status.NOT_FOUND, null, "stream not found");
        }
        if (close && body == null) return s.append(streamSeq, null, true, now);
        if (contentType == null || contentType.isBlank()) return new AppendOutcome(AppendOutcome.Status.BAD_REQUEST, null, "missing Content-Type");
        if (!normalizeContentType(s.meta.config().contentType()).equals(normalizeContentType(contentType))) {
            return new AppendOutcome(AppendOutcome.Status.CONFLICT, null, "content-type mismatch");
        }
        if (body == null) return new AppendOutcome(AppendOutcome.Status.BAD_REQUEST, null, "empty body");
        return s.append(streamSeq, body, close, now);
    }

    @Override
    public boolean delete(URI url) {
        return streams.remove(url) != null;
    }

    @Override
    public Optional<StreamMetadata> head(URI url) {
        StreamState s = streams.get(url);
        if (s == null) return Optional.empty();
        Instant now = clock.instant();
        if (s.isExpired(now)) {
            streams.remove(url, s);
            return Optional.empty();
        }
        s.lock.lock();
        try {
            return Optional.of(s.snapshotMeta(now));
        } finally {
            s.lock.unlock();
        }
    }

    @Override
    public ReadOutcome read(URI url, Offset startOffset, int maxBytesOrMessages) throws Exception {
        StreamState s = streams.get(url);
        if (s == null) return new ReadOutcome(ReadOutcome.Status.NOT_FOUND, null, null, null, false, null, null);
        Instant now = clock.instant();
        if (s.isExpired(now)) {
            streams.remove(url, s);
            return new ReadOutcome(ReadOutcome.Status.NOT_FOUND, null, null, null, false, null, null);
        }

        int limit = maxBytesOrMessages <= 0 ? (s.isJson() ? DEFAULT_MAX_MESSAGES : DEFAULT_MAX_BYTES) : maxBytesOrMessages;
        return s.read(startOffset, limit, now);
    }

    @Override
    public boolean await(URI url, Offset startOffset, Duration timeout) throws Exception {
        StreamState s = streams.get(url);
        if (s == null) return false;
        Instant now = clock.instant();
        if (s.isExpired(now)) {
            streams.remove(url, s);
            return false;
        }
        return s.await(startOffset, timeout);
    }

    private static StreamCodecRegistry defaultRegistry() {
        List<StreamCodec> codecs = new ArrayList<>();
        ServiceLoader<StreamCodecProvider> loader = ServiceLoader.load(StreamCodecProvider.class);
        for (StreamCodecProvider provider : loader) {
            codecs.addAll(provider.codecs());
        }
        return contentType -> {
            String normalized = normalizeContentType(contentType);
            return codecs.stream()
                    .filter(codec -> normalizeContentType(codec.contentType()).equals(normalized))
                    .findFirst();
        };
    }

    private static String normalizeContentType(String contentType) {
        if (contentType == null) return "";
        int semi = contentType.indexOf(';');
        String base = semi >= 0 ? contentType.substring(0, semi) : contentType;
        return base.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static final class StreamState {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition dataArrived = lock.newCondition();

        private final StreamMetadata meta;
        private final StreamCodec codec;
        private final StreamCodec.State state;
        private final OffsetGenerator offsetGenerator;
        private final Clock clock;
        private volatile Instant expiresAt;
        private Offset nextOffset;
        private String lastSeq;
        private boolean closed;

        private StreamState(
                StreamMetadata meta,
                StreamCodec codec,
                StreamCodec.State state,
                Offset nextOffset,
                OffsetGenerator offsetGenerator,
                Clock clock,
                Instant expiresAt
        ) {
            this.meta = meta;
            this.closed = meta.config().closed();
            this.codec = codec;
            this.state = state;
            this.nextOffset = nextOffset;
            this.offsetGenerator = offsetGenerator;
            this.clock = clock;
            this.expiresAt = expiresAt;
        }

        static StreamState createNew(
                StreamConfig config,
                StreamCodecRegistry codecRegistry,
                OffsetGenerator offsetGenerator,
                Clock clock,
                Instant now
        ) {
            String ct = normalizeContentType(config.contentType());
            StreamCodec codec;
            if ("application/json".equals(ct)) {
                codec = codecRegistry.find(ct).orElseThrow(() ->
                        new IllegalArgumentException("application/json requires an installed JSON codec module"));
            } else {
                codec = codecRegistry.find(ct).orElseGet(ByteStreamCodec::new);
            }
            StreamCodec.State st = codec.createEmpty();
            Offset next = Offset.beginning();
            Instant expiresAt = resolveExpiresAt(config, now);
            StreamMetadata meta = new StreamMetadata(UUID.randomUUID().toString().replace("-", ""), config, next, null, config.expiresAt().orElse(null));
            return new StreamState(meta, codec, st, next, offsetGenerator, clock, expiresAt);
        }

        boolean isJson() {
            return "application/json".equals(normalizeContentType(meta.config().contentType()));
        }

        StreamMetadata snapshotMeta(Instant now) {
            Long ttlSecondsRemaining = null;
            if (meta.config().ttlSeconds().isPresent()) {
                ttlSecondsRemaining = calculateTtlRemaining(expiresAt, now);
            }
            Instant expiresAtHeader = meta.config().expiresAt().orElse(null);
            return new StreamMetadata(meta.internalStreamId(), meta.config(), nextOffset, ttlSecondsRemaining, expiresAtHeader, closed);
        }

        boolean isExpired(Instant now) {
            return expiresAt != null && !expiresAt.isAfter(now);
        }

        CreateOutcome existing(StreamConfig requested, Instant now) {
            lock.lock();
            try {
                boolean match = sameConfig(meta.config(), requested) && closed == requested.closed();
                return new CreateOutcome(match ? CreateOutcome.Status.EXISTS_MATCH : CreateOutcome.Status.EXISTS_CONFLICT,
                        snapshotMeta(now), nextOffset);
            } finally {
                lock.unlock();
            }
        }

        AppendOutcome append(String streamSeq, InputStream body, boolean close, Instant now) throws Exception {
            lock.lock();
            try {
                if (closed) {
                    return new AppendOutcome(close && body == null ? AppendOutcome.Status.APPENDED : AppendOutcome.Status.CLOSED,
                            nextOffset, null);
                }
                if (streamSeq != null && lastSeq != null && streamSeq.compareTo(lastSeq) <= 0) {
                    return new AppendOutcome(AppendOutcome.Status.CONFLICT, null, "Stream-Seq regression");
                }
                if (body != null) {
                    try {
                        codec.append(state, body);
                    } catch (IllegalArgumentException iae) {
                        return new AppendOutcome(AppendOutcome.Status.BAD_REQUEST, null, iae.getMessage());
                    }
                    nextOffset = offsetGenerator.next(nextOffset, codec.size(state));
                }
                if (streamSeq != null) lastSeq = streamSeq;
                closed = close;
                renewTtl(now);
                dataArrived.signalAll();
                return new AppendOutcome(AppendOutcome.Status.APPENDED, nextOffset, null);
            } finally {
                lock.unlock();
            }
        }

        private void renewTtl(Instant now) {
            meta.config().ttlSeconds().ifPresent(ttl -> {
                Instant expiry = now.plusSeconds(ttl);
                if (expiry.isAfter(expiresAt)) expiresAt = expiry;
            });
        }

        ReadOutcome read(Offset startOffset, int limit, Instant now) throws Exception {
            if (isExpired(clock.instant())) {
                return new ReadOutcome(ReadOutcome.Status.NOT_FOUND, null, null, null, false, null, null);
            }

            long pos = decodeStart(startOffset);
            if (pos < 0) return new ReadOutcome(ReadOutcome.Status.BAD_REQUEST, null, null, null, false, null, null);

            lock.lock();
            try {
                long tail = codec.size(state);
                long start = Math.min(pos, tail);

                StreamCodec.ReadChunk chunk = codec.read(state, start, limit);
                renewTtl(now);
                Offset next = offsetGenerator.next(nextOffset, chunk.nextPosition());
                Offset startOffsetForEtag = offsetGenerator.next(nextOffset, start);
                String etag = "\"" + meta.internalStreamId() + ":" + startOffsetForEtag.value() + ":" + next.value() + (closed ? ":closed" : "") + "\"";

                return new ReadOutcome(ReadOutcome.Status.OK, chunk.body(), meta.config().contentType(), next, chunk.upToDate(), etag, null, closed && chunk.upToDate());
            } finally {
                lock.unlock();
            }
        }

        boolean await(Offset startOffset, Duration timeout) throws Exception {
            long pos = decodeStart(startOffset);
            lock.lock();
            try {
                long tail = codec.size(state);
                if (closed || pos < tail) return true;

                long nanos = timeout.toNanos();
                while (nanos > 0) {
                    nanos = dataArrived.awaitNanos(nanos);
                    long newTail = codec.size(state);
                    if (closed || pos < newTail) return true;
                }
                return false;
            } finally {
                lock.unlock();
            }
        }

        private static boolean sameConfig(StreamConfig a, StreamConfig b) {
            return normalizeContentType(a.contentType()).equals(normalizeContentType(b.contentType()))
                    && a.ttlSeconds().equals(b.ttlSeconds())
                    && a.expiresAt().equals(b.expiresAt());
        }

        private static long decodeStart(Offset off) {
            if (off == null) return 0;
            if ("-1".equals(off.value())) return 0;
            try {
                return Long.parseLong(off.value(), 36);
            } catch (Exception e) {
                return -1;
            }
        }

        private static Instant resolveExpiresAt(StreamConfig config, Instant now) {
            Optional<Long> ttlSeconds = config.ttlSeconds();
            if (ttlSeconds.isPresent()) {
                return now.plusSeconds(ttlSeconds.get());
            }
            return config.expiresAt().orElse(null);
        }

        private static Long calculateTtlRemaining(Instant expiresAt, Instant now) {
            if (expiresAt == null) return null;
            long seconds = Duration.between(now, expiresAt).getSeconds();
            return Math.max(seconds, 0L);
        }
    }

    private static final class ByteStreamCodec implements StreamCodec {
        @Override
        public String contentType() {
            return "application/octet-stream";
        }

        @Override
        public State createEmpty() {
            return new ByteState();
        }

        @Override
        public void applyInitial(State state, InputStream body) throws Exception {
            if (body == null) return;
            ((ByteState) state).writeBytes(body.readAllBytes());
        }

        @Override
        public void append(State state, InputStream body) throws Exception {
            byte[] bytes = body.readAllBytes();
            if (bytes.length == 0) throw new IllegalArgumentException("empty body");
            ((ByteState) state).writeBytes(bytes);
        }

        @Override
        public ReadChunk read(State state, long start, int limit) {
            ByteState st = (ByteState) state;
            int from = (int) Math.min(st.size(), Math.max(0, start));
            int end = from + Math.min(st.size() - from, Math.max(0, limit));
            return new ReadChunk(st.slice(from, end), end, end == st.size());
        }

        @Override
        public long size(State state) {
            return ((ByteState) state).size();
        }

        private static final class ByteState extends ByteArrayOutputStream implements State {
            byte[] slice(int from, int end) {
                return Arrays.copyOfRange(buf, from, end);
            }
        }
    }
}

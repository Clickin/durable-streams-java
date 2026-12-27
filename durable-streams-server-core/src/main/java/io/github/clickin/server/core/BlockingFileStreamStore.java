package io.github.clickin.server.core;

import io.github.clickin.core.Offset;
import io.github.clickin.json.spi.JsonCodec;
import io.github.clickin.json.spi.JsonException;
import io.github.clickin.server.core.metadata.FileStreamMetadata;
import io.github.clickin.server.core.metadata.MetadataStore;
import io.github.clickin.server.core.metadata.RocksDbMetadataStore;
import io.github.clickin.server.spi.*;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Production-ready file-based {@link StreamStore} implementation.
 *
 * <p>Features:
 * <ul>
 *   <li>Synchronous File I/O optimized for Virtual Threads (Java 21+)</li>
 *   <li>Per-stream locking for strict consistency</li>
 *   <li>Persistent metadata using RocksDB (via {@code durable-streams-server-core} dependency)</li>
 * </ul>
 *
 * <p>This store is the recommended implementation for production deployments.
 */
public final class BlockingFileStreamStore implements StreamStore, AutoCloseable {

    private static final String DATA_FILE = "data.bin";
    private static final byte[] EMPTY_JSON_ARRAY = "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    private final Path baseDir;
    private final Forks forks;
    private final SharedState state;

    ProducerRegistry producers() {
        return state.producers;
    }

    Forks forks() {
        return forks;
    }

    private final Clock clock;
    private final MetadataStore metadataStore;
    private final StreamCodecRegistry codecs;
    private final Optional<JsonCodec> jsonCodec;

    // All handles on the same RocksDB must serialize writes and wake each other's readers.
    private static final class SharedState {
        final ProducerRegistry producers = new ProducerRegistry();
        final ConcurrentHashMap<URI, ConcurrentLinkedQueue<CompletableFuture<Boolean>>> awaiters = new ConcurrentHashMap<>();
        final ReentrantLock[] locks = java.util.stream.Stream.generate(ReentrantLock::new)
                .limit(256).toArray(ReentrantLock[]::new);
    }

    private ReentrantLock writeLock(URI url) {
        return state.locks[Math.floorMod(url.hashCode(), state.locks.length)];
    }

    private static final ConcurrentHashMap<Path, SharedMetadataStore> SHARED_METADATA = new ConcurrentHashMap<>();

    /**
     * Creates a new store with default settings.
     *
     * @param baseDir the directory to store streams in
     */
    public BlockingFileStreamStore(Path baseDir) {
        this(baseDir, Clock.systemUTC(), null, ServiceLoaderCodecRegistry.defaultRegistry());
    }

    /**
     * Creates a new store with a custom clock.
     *
     * @param baseDir the directory to store streams in
     * @param clock the clock to use
     */
    public BlockingFileStreamStore(Path baseDir, Clock clock) {
        this(baseDir, clock, null, ServiceLoaderCodecRegistry.defaultRegistry());
    }

    /**
     * Creates a new store with a custom metadata store.
     *
     * @param baseDir the directory to store streams in
     * @param metadataStore the metadata store to use (if null, a default shared RocksDB store is used)
     */
    public BlockingFileStreamStore(Path baseDir, MetadataStore metadataStore) {
        this(baseDir, Clock.systemUTC(), metadataStore, ServiceLoaderCodecRegistry.defaultRegistry());
    }

    /**
     * Creates a new store with full configuration.
     *
     * @param baseDir the directory to store streams in
     * @param clock the clock to use
     * @param metadataStore the metadata store to use (if null, a default shared RocksDB store is used)
     * @param codecs the codec registry to use
     */
    public BlockingFileStreamStore(Path baseDir, Clock clock, MetadataStore metadataStore, StreamCodecRegistry codecs) {
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.metadataStore = metadataStore != null ? metadataStore : defaultMetadataStore(baseDir);
        this.state = this.metadataStore instanceof SharedMetadataStore shared ? shared.state : new SharedState();
        this.forks = new Forks(this, this.metadataStore instanceof SharedMetadataStore shared
                ? shared.forks : new ForkMetadata(baseDir));
        this.codecs = Objects.requireNonNull(codecs, "codecs");
        this.jsonCodec = loadJsonCodec();

        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }


    private static MetadataStore defaultMetadataStore(Path baseDir) {
        Path metadataDir = baseDir.resolve("metadata").toAbsolutePath().normalize();
        return SHARED_METADATA.compute(metadataDir, (key, existing) -> {
            if (existing == null) {
                return new SharedMetadataStore(key);
            }
            existing.retain();
            return existing;
        });
    }

    @Override
    public CreateOutcome create(URI url, StreamConfig config, InputStream initialBody) throws Exception {
        return create(url, config, initialBody, null, 0);
    }

    CreateOutcome createFork(URI url, StreamConfig config, ForkMetadata.Origin origin,
                             StreamMetadata parent, byte[] initial) throws Exception {
        Path source = resolveStreamDir(origin.source(), parent.internalStreamId()).resolve(DATA_FILE);
        long end = origin.offset() + origin.subOffset();
        if (isJson(config.contentType())) {
            end = jsonBoundary(source, origin.offset(), origin.subOffset(), decodeOffsetStrict(parent.nextOffset()));
        }
        return create(url, config, initial.length == 0 ? null : new ByteArrayInputStream(initial), source, end);
    }

    private CreateOutcome create(URI url, StreamConfig config, InputStream initialBody,
                                 Path source, long prefixLength) throws Exception {
        Instant now = clock.instant();
        ReentrantLock lock = writeLock(url);
        lock.lock();
        try {
            Optional<FileStreamMetadata> existing = metadataStore.get(url);
            if (existing.isPresent()) {
                FileStreamMetadata meta = existing.get();
                if (meta.isExpired(now)) {
                    deleteStreamSync(url, meta);
                } else {
                    if (meta.closed() != config.closed() || !sameConfig(meta.config(), config)) {
                        return new CreateOutcome(CreateOutcome.Status.EXISTS_CONFLICT, toMetadata(meta, now), meta.nextOffset());
                    }
                    return new CreateOutcome(CreateOutcome.Status.EXISTS_MATCH, toMetadata(meta, now), meta.nextOffset());
                }
            }

            String id = generateStreamId();
            Path streamDir = resolveStreamDir(url, id);
            Path dataPath = streamDir.resolve(DATA_FILE);
            Files.createDirectory(streamDir);

            try {
                long dataSize;
                try (FileChannel channel = FileChannel.open(dataPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    if (prefixLength > 0) {
                        try (FileChannel input = FileChannel.open(source)) {
                            long copied = 0;
                            while (copied < prefixLength) {
                                long n = input.transferTo(copied, prefixLength - copied, channel);
                                if (n == 0) throw new EOFException("Incomplete fork source");
                                copied += n;
                            }
                        }
                    }
                    if (initialBody != null) {
                        if (!isJson(config.contentType())) {
                            writeBinary(channel, initialBody);
                        } else if (jsonCodec.isPresent()) {
                            appendJson(channel, initialBody);
                        } else if (!isEmptyJsonArray(initialBody.readAllBytes())) {
                            throw new IllegalArgumentException("application/json requires an installed JSON codec module");
                        }
                    }
                    dataSize = channel.position();
                }
                Offset nextOffset = new Offset(LexiLong.encode(dataSize));
                FileStreamMetadata meta = new FileStreamMetadata(id, config, nextOffset, resolveExpiresAt(config, now));
                metadataStore.put(url, meta);
                return new CreateOutcome(CreateOutcome.Status.CREATED, toMetadata(meta, now), nextOffset);
            } catch (Exception failure) {
                try {
                    Files.deleteIfExists(dataPath);
                    Files.deleteIfExists(streamDir);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public AppendOutcome append(URI url, String contentType, String streamSeq, InputStream body) throws Exception {
        return append(url, contentType, streamSeq, body, false);
    }

    @Override
    public AppendOutcome append(URI url, String contentType, String streamSeq, InputStream body, boolean close) throws Exception {
        ReentrantLock lock = writeLock(url);
        lock.lock();
        try {
            Optional<FileStreamMetadata> metaOpt = metadataStore.get(url);
            if (metaOpt.isEmpty()) return new AppendOutcome(AppendOutcome.Status.NOT_FOUND, null, "Stream not found");

            FileStreamMetadata meta = metaOpt.get();
            if (meta.isExpired(clock.instant())) {
                deleteStreamSync(url, meta);
                return new AppendOutcome(AppendOutcome.Status.NOT_FOUND, null, "Stream expired");
            }

            if (meta.closed()) {
                return new AppendOutcome(close && body == null ? AppendOutcome.Status.APPENDED : AppendOutcome.Status.CLOSED,
                        meta.nextOffset(), null);
            }
            if (body == null && !close) return new AppendOutcome(AppendOutcome.Status.BAD_REQUEST, null, "empty body");
            if (body != null && !normalizeContentType(meta.config().contentType()).equals(normalizeContentType(contentType))) {
                return new AppendOutcome(AppendOutcome.Status.CONFLICT, null, "Content-Type mismatch");
            }

            // Sequence check
            if (streamSeq != null && meta.lastSeq() != null && streamSeq.compareTo(meta.lastSeq()) <= 0) {
                return new AppendOutcome(AppendOutcome.Status.CONFLICT, null, "Stream-Seq regression");
            }

            Offset newOffset = meta.nextOffset();
            if (body != null) {
                Path dataPath = resolveStreamDir(url, meta.streamId()).resolve(DATA_FILE);
                long currentSize = decodeOffsetStrict(meta.nextOffset());
                try (FileChannel channel = FileChannel.open(dataPath, StandardOpenOption.WRITE)) {
                    // Overwrite any uncommitted bytes left by a failed request.
                    channel.position(currentSize);
                    long written = isJson(contentType) ? appendJson(channel, body) : writeBinary(channel, body);
                    if (written == 0) return new AppendOutcome(AppendOutcome.Status.BAD_REQUEST, null, "empty body");
                    newOffset = new Offset(LexiLong.encode(currentSize + written));
                } catch (IllegalArgumentException invalid) {
                    return new AppendOutcome(AppendOutcome.Status.BAD_REQUEST, null, invalid.getMessage());
                }
            }
            FileStreamMetadata newMeta = new FileStreamMetadata(meta.streamId(), meta.config(), newOffset,
                    resolveExpiresAt(meta.config(), clock.instant()), streamSeq != null ? streamSeq : meta.lastSeq(), close);
            metadataStore.put(url, newMeta);

            notifyWaiters(url);

            return new AppendOutcome(AppendOutcome.Status.APPENDED, newOffset, null);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean delete(URI url) throws Exception {
        ReentrantLock lock = writeLock(url);
        lock.lock();
        try {
            FileStreamMetadata meta = metadataStore.get(url).orElse(null);
            if (meta == null) return false;
            deleteStreamSync(url, meta);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<StreamMetadata> head(URI url) {
        Instant now = clock.instant();
        return metadataStore.get(url).filter(m -> !m.isExpired(now)).map(m -> toMetadata(m, now));
    }

    @Override
    public ReadOutcome read(URI url, Offset startOffset, int limit) throws Exception {
        Optional<FileStreamMetadata> metaOpt = metadataStore.get(url);
        if (metaOpt.isEmpty() || metaOpt.get().isExpired(clock.instant())) {
            return new ReadOutcome(ReadOutcome.Status.NOT_FOUND, null, null, null, false, null, null);
        }
        FileStreamMetadata meta = metaOpt.get();
        Path dataPath = resolveStreamDir(url, meta.streamId()).resolve(DATA_FILE);
        long startPos = decodeOffsetStrict(startOffset);
        if (meta.config().ttlSeconds().isPresent()) renewTtl(url, meta);
        long fileSize = decodeOffsetStrict(meta.nextOffset());

        if (startPos >= fileSize) {
            byte[] body = isJson(meta.config().contentType()) ? EMPTY_JSON_ARRAY : new byte[0];
            Offset tail = new Offset(LexiLong.encode(fileSize));
            String etag = generateEtag(meta, startPos, fileSize);
            return new ReadOutcome(ReadOutcome.Status.OK, body, meta.config().contentType(), tail, true, etag, null, meta.closed());
        }

        if (isJson(meta.config().contentType())) {
            return readJson(dataPath, meta, startPos, limit, fileSize);
        } else {
            return readBinary(dataPath, meta, startPos, limit, fileSize);
        }
    }

    private void renewTtl(URI url, FileStreamMetadata snapshot) {
        ReentrantLock lock = writeLock(url);
        lock.lock();
        try {
            // A concurrent append may have advanced the offset since the read started.
            FileStreamMetadata current = metadataStore.get(url).orElse(null);
            if (current == null || !current.streamId().equals(snapshot.streamId())) return;
            Instant expiry = resolveExpiresAt(current.config(), clock.instant());
            if (expiry.toEpochMilli() > current.expiresAt().toEpochMilli()) {
                metadataStore.put(url, new FileStreamMetadata(current.streamId(), current.config(), current.nextOffset(),
                        expiry, current.lastSeq(), current.closed()));
            }
        } finally {
            lock.unlock();
        }
    }

    private String generateEtag(FileStreamMetadata meta, long start, long end) {
        return meta.streamId() + ":" + LexiLong.encode(start) + ":" + LexiLong.encode(end) + (meta.closed() ? ":closed" : "");
    }

    private ReadOutcome readBinary(Path path, FileStreamMetadata meta, long start, int limit, long fileSize) {
        int effectiveLimit = limit <= 0 ? 64 * 1024 : Math.min(limit, 1024 * 1024);
        int toRead = (int) Math.min(effectiveLimit, fileSize - start);

        ReadOutcome.FileRegion region = new ReadOutcome.FileRegion(path, start, toRead);
        long nextPos = start + toRead;
        boolean upToDate = nextPos >= fileSize;
        Offset nextOffset = new Offset(LexiLong.encode(nextPos));
        String etag = generateEtag(meta, start, nextPos);

        return new ReadOutcome(ReadOutcome.Status.OK, null, meta.config().contentType(), nextOffset, upToDate, etag, null, region, upToDate && meta.closed());
    }

    // File offsets count NDJSON bytes; sub-offsets count complete records after the anchor.
    private static long jsonBoundary(Path path, long anchor, long messages, long tail) throws IOException {
        try (FileChannel file = FileChannel.open(path)) {
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            if (anchor > 0) {
                buffer.limit(1);
                if (file.read(buffer, anchor - 1) != 1 || buffer.get(0) != '\n') {
                    throw new IllegalArgumentException("offset is not a JSON message boundary");
                }
            }
            long position = anchor;
            while (messages > 0 && position < tail) {
                buffer.clear().limit((int) Math.min(buffer.capacity(), tail - position));
                int count = file.read(buffer, position);
                if (count <= 0) throw new EOFException("Incomplete fork source");
                for (int i = 0; i < count; i++) {
                    if (buffer.get(i) == '\n' && --messages == 0) return position + i + 1;
                }
                position += count;
            }
            if (messages > 0) throw new IllegalArgumentException("JSON sub-offset past tail");
            return anchor;
        }
    }

    private ReadOutcome readJson(Path path, FileStreamMetadata meta, long start, int maxMessages, long fileSize) throws IOException {
        int limit = maxMessages <= 0 ? 100 : maxMessages;
        try (FileChannel channel = FileChannel.open(path)) {
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write('[');
            int messages = 0;
            long position = start;
            while (position < fileSize && messages < limit) {
                buffer.clear().limit((int) Math.min(buffer.capacity(), fileSize - position));
                int count = channel.read(buffer, position);
                if (count <= 0) throw new EOFException("Incomplete JSON stream");
                byte[] bytes = buffer.array();
                for (int i = 0; i < count; i++) {
                    if (bytes[i] != '\n') continue;
                    bytes[i] = ',';
                    if (++messages == limit) {
                        count = i + 1;
                        break;
                    }
                }
                body.write(bytes, 0, count);
                position += count;
            }
            byte[] result = body.toByteArray();
            if (result[result.length - 1] != ',') throw new EOFException("Incomplete JSON record");
            result[result.length - 1] = ']';
            boolean atTail = position == fileSize;
            return new ReadOutcome(ReadOutcome.Status.OK, result, meta.config().contentType(),
                    new Offset(LexiLong.encode(position)), atTail, generateEtag(meta, start, position),
                    null, atTail && meta.closed());
        }
    }

    private static boolean isEmptyJsonArray(byte[] raw) {
        int start = 0;
        while (start < raw.length && Character.isWhitespace((char) raw[start])) {
            start++;
        }
        int end = raw.length - 1;
        while (end >= start && Character.isWhitespace((char) raw[end])) {
            end--;
        }
        if (end < start) {
            return true;
        }
        return end - start == 1 && raw[start] == '[' && raw[end] == ']';
    }

    private long appendJson(FileChannel channel, InputStream body) throws IOException {
        byte[] raw = body.readAllBytes();
        if (raw.length == 0) return 0;

        JsonCodec codec = requireJsonCodec();
        try {
            Object value = codec.readValue(raw, Object.class);
            long start = channel.position();
            if (value instanceof List<?> values) {
                if (values.isEmpty()) return 0;
                var output = new BufferedOutputStream(java.nio.channels.Channels.newOutputStream(channel));
                for (Object item : values) {
                    output.write(codec.writeBytes(item));
                    output.write('\n');
                }
                output.flush();
            } else {
                byte[] bytes = codec.writeBytes(value);
                writeFully(channel, ByteBuffer.wrap(bytes));
                writeFully(channel, ByteBuffer.wrap(new byte[]{'\n'}));
            }
            return channel.position() - start;
        } catch (JsonException e) {
            throw new IllegalArgumentException("invalid json", e);
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) channel.write(data);
    }

    private long writeBinary(FileChannel channel, InputStream in) throws IOException {
        if (in instanceof ByteBufferInputStream source) {
            ByteBuffer data = source.drain();
            int length = data.remaining();
            writeFully(channel, data);
            return length;
        }
        if (in instanceof ByteArrayInputStream) {
            // JDK array streams can write the whole payload directly to the channel adapter.
            long length = in.transferTo(java.nio.channels.Channels.newOutputStream(channel));
            if (length == 0) throw new IllegalArgumentException("empty body");
            return length;
        }
        byte[] buf = new byte[8192];
        long total = 0;
        int read = in.read(buf);
        if (read == -1) throw new IllegalArgumentException("empty body");
        
        while (read != -1) {
            writeFully(channel, ByteBuffer.wrap(buf, 0, read));
            total += read;
            read = in.read(buf);
        }
        return total;
    }

    @Override
    public boolean await(URI url, Offset startOffset, Duration timeout) throws Exception {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        ReentrantLock lock = writeLock(url);
        ConcurrentLinkedQueue<CompletableFuture<Boolean>> queue;
        lock.lock();
        try {
            FileStreamMetadata meta = metadataStore.get(url).orElse(null);
            if (meta == null || meta.isExpired(clock.instant())) return false;
            if (meta.closed() || decodeOffsetStrict(meta.nextOffset()) > decodeOffsetStrict(startOffset)) return true;
            queue = state.awaiters.computeIfAbsent(url, k -> new ConcurrentLinkedQueue<>());
            queue.add(future);
        } finally {
            lock.unlock();
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return false;
        } finally {
            if (queue.remove(future)) {
                lock.lock();
                try {
                    if (queue.isEmpty()) state.awaiters.remove(url, queue);
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    private void notifyWaiters(URI url) {
        ConcurrentLinkedQueue<CompletableFuture<Boolean>> queue = state.awaiters.remove(url);
        if (queue != null) {
            CompletableFuture<Boolean> f;
            while ((f = queue.poll()) != null) {
                f.complete(true);
            }
        }
    }

    private JsonCodec requireJsonCodec() {
        return jsonCodec.orElseThrow(() ->
                new IllegalArgumentException("application/json requires an installed JSON codec module"));
    }

    private static Optional<JsonCodec> loadJsonCodec() {
        ServiceLoader<JsonCodec> loader = ServiceLoader.load(JsonCodec.class, Thread.currentThread().getContextClassLoader());
        Iterator<JsonCodec> iterator = loader.iterator();
        if (iterator.hasNext()) {
            return Optional.ofNullable(iterator.next());
        }
        return Optional.empty();
    }

    @Override
    public void close() throws IOException {
        if (metadataStore instanceof SharedMetadataStore shared) {
            SHARED_METADATA.computeIfPresent(shared.metadataDir, (key, current) -> {
                if (current != shared || !shared.release()) return current;
                shared.closeDelegate();
                return null;
            });
            return;
        }
        metadataStore.close();
    }

    private static final class SharedMetadataStore implements MetadataStore {
        private final Path metadataDir;
        private final RocksDbMetadataStore delegate;
        private final ForkMetadata forks;
        private final SharedState state = new SharedState();
        private final AtomicInteger refCount = new AtomicInteger(1);

        private SharedMetadataStore(Path metadataDir) {
            this.metadataDir = metadataDir;
            this.forks = new ForkMetadata(metadataDir.getParent());
            this.delegate = new RocksDbMetadataStore(metadataDir);
        }

        private void retain() {
            refCount.incrementAndGet();
        }

        private boolean release() {
            return refCount.decrementAndGet() == 0;
        }

        private void closeDelegate() {
            delegate.close();
        }

        @Override
        public Optional<FileStreamMetadata> get(URI url) {
            return delegate.get(url);
        }

        @Override
        public void put(URI url, FileStreamMetadata meta) {
            delegate.put(url, meta);
        }

        @Override
        public boolean delete(URI url) {
            return delegate.delete(url);
        }

        @Override
        public void close() {
        }
    }

    private void deleteStreamSync(URI url, FileStreamMetadata meta) throws IOException {
        Path dir = resolveStreamDir(url, meta.streamId());
        metadataStore.delete(url);
        notifyWaiters(url);
        Files.deleteIfExists(dir.resolve(DATA_FILE));
        Files.deleteIfExists(dir);
    }

    private Path resolveStreamDir(URI url, String id) {
        // Legacy directories used a 32-bit URL hash, which can collide across streams.
        return baseDir.resolve(id.startsWith("s-") ? id : Integer.toHexString(url.toString().hashCode()));
    }

    private boolean isJson(String contentType) {
        if (contentType == null) return false;
        return contentType.toLowerCase().contains("application/json");
    }

    private String normalizeContentType(String ct) {
        if (ct == null) return "";
        int idx = ct.indexOf(";");
        return (idx >= 0 ? ct.substring(0, idx) : ct).trim().toLowerCase();
    }

    private long decodeOffsetStrict(Offset off) {
        if (off == null || "-1".equals(off.value())) return 0;
        String val = off.value();
        for (int i=0; i<val.length(); i++) {
            char c = val.charAt(i);
            if (!Character.isLetterOrDigit(c)) throw new IllegalArgumentException("invalid offset");
        }
        try { return LexiLong.decode(val); } catch (Exception e) { throw new IllegalArgumentException("invalid offset"); }
    }

    private String generateStreamId() {
        return "s-" + UUID.randomUUID();
    }

    private StreamMetadata toMetadata(FileStreamMetadata meta, Instant now) {
        Long ttl = meta.config().ttlSeconds().isEmpty() ? null : Math.max(0, Duration.between(now, meta.expiresAt()).getSeconds());
        return new StreamMetadata(meta.streamId(), meta.config(), meta.nextOffset(), ttl, meta.config().expiresAt().orElse(null), meta.closed());
    }

    private Instant resolveExpiresAt(StreamConfig config, Instant now) {
        if (config.ttlSeconds().isPresent()) return now.plusSeconds(config.ttlSeconds().get());
        return config.expiresAt().orElse(null);
    }

    private boolean sameConfig(StreamConfig a, StreamConfig b) {
        boolean ctMatch = normalizeContentType(a.contentType()).equals(normalizeContentType(b.contentType()));
        boolean ttlMatch = a.ttlSeconds().equals(b.ttlSeconds());
        boolean expMatch = a.expiresAt().equals(b.expiresAt());
        return ctMatch && ttlMatch && expMatch;
    }
}

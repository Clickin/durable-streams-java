package io.github.clickin.server.core;

import io.github.clickin.core.Offset;
import io.github.clickin.server.spi.CursorPolicy;
import io.github.clickin.server.spi.ReadOutcome;
import io.github.clickin.server.spi.StreamStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Streams paired data/control events until the stream closes or the connection times out.
 *
 * <p>This is a reference implementation and intentionally simple.
 */
final class FlowingSsePublisher implements Flow.Publisher<SseFrame> {

    private final StreamStore store;
    private final CursorPolicy cursorPolicy;
    private final java.net.URI url;
    private final Offset startOffset;
    private final boolean base64;
    private final String clientCursor;
    private final int maxChunkSize;
    private final Duration maxDuration;
    private final Clock clock;

    FlowingSsePublisher(
            StreamStore store,
            CursorPolicy cursorPolicy,
            java.net.URI url,
            Offset offset,
            String clientCursor,
            int maxChunkSize,
            Duration maxDuration,
            Clock clock,
            boolean base64
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.cursorPolicy = Objects.requireNonNull(cursorPolicy, "cursorPolicy");
        this.url = Objects.requireNonNull(url, "url");
        this.startOffset = Objects.requireNonNull(offset, "offset");
        this.base64 = base64;
        this.clientCursor = clientCursor;
        this.maxChunkSize = maxChunkSize;
        this.maxDuration = maxDuration;
        this.clock = clock;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super SseFrame> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        Sub subscription = new Sub(subscriber);
        subscriber.onSubscribe(subscription);
        new Thread(subscription, "durable-streams-sse-publisher").start();
    }

    private final class Sub implements Flow.Subscription, Runnable {
        private final Flow.Subscriber<? super SseFrame> sub;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicLong demand = new AtomicLong();

        Sub(Flow.Subscriber<? super SseFrame> sub) {
            this.sub = sub;
        }

        @Override
        public void request(long n) {
            if (n <= 0) return;
            demand.updateAndGet(current -> current > Long.MAX_VALUE - n ? Long.MAX_VALUE : current + n);
        }

        @Override
        public void cancel() {
            cancelled.set(true);
        }

        @Override
        public void run() {
            Instant deadline = clock.instant().plus(maxDuration);
            Offset offset = startOffset;
            Offset lastControlOffset = null;
            SseFrame pendingControl = null;
            boolean closed = false;
            try {
                while (!cancelled.get()) {
                    boolean requested = demand.get() > 0;
                    // Finish a data/control pair even when the deadline passed during delivery.
                    if (pendingControl != null && requested) {
                        demand.decrementAndGet();
                        sub.onNext(pendingControl);
                        pendingControl = null;
                        if (closed) break;
                        continue;
                    }

                    if (!clock.instant().isBefore(deadline)) break;
                    if (!requested) {
                        Thread.sleep(5);
                        continue;
                    }
                    ReadOutcome out = store.read(url, offset, maxChunkSize);
                    if (out.status() != ReadOutcome.Status.OK) {
                        sub.onError(new IllegalStateException("SSE read failed: " + out.status()));
                        return;
                    }

                    offset = out.nextOffset();
                    closed = out.closed() && out.upToDate();
                    boolean hasData = DurableStreamsHandler.hasData(out);
                    if (!hasData && !closed && offset.equals(lastControlOffset)) {
                        store.await(url, offset, Duration.ofSeconds(5));
                        continue;
                    }

                    String cursor = closed ? null : cursorPolicy.nextCursor(clientCursor);
                    pendingControl = new SseFrame("control",
                            SseUtils.renderControlJson(offset.value(), cursor, out.upToDate(), closed));
                    lastControlOffset = offset;
                    if (hasData) {
                        byte[] body = loadBodyBytes(out);
                        String data = base64 ? Base64.getEncoder().encodeToString(body)
                                : new String(body, java.nio.charset.StandardCharsets.UTF_8);
                        demand.decrementAndGet();
                        sub.onNext(new SseFrame("data", data));
                    }
                }
                sub.onComplete();
            } catch (Throwable t) {
                sub.onError(t);
            }
        }
    }

    private static byte[] loadBodyBytes(ReadOutcome out) throws java.io.IOException {
        if (out.body() != null) {
            return out.body();
        }
        if (out.fileRegion().isEmpty()) {
            return new byte[0];
        }
        ReadOutcome.FileRegion region = out.fileRegion().get();
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(region.path(), java.nio.file.StandardOpenOption.READ)) {
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(region.length());
            channel.position(region.position());
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    break;
                }
            }
            return buffer.array();
        }
    }
}

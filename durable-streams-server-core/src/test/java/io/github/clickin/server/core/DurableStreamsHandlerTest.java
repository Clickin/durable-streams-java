package io.github.clickin.server.core;

import io.github.clickin.core.Protocol;
import io.github.clickin.server.spi.RateLimiter;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class DurableStreamsHandlerTest {

    @Test
    void createAppendReadRoundTrip() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        URI stream = URI.create("http://localhost/streams/test");

        ServerResponse created = handler.handle(request(
                HttpMethod.PUT,
                stream,
                headers("Content-Type", "application/octet-stream"),
                "hello".getBytes()
        ));
        assertThat(created.status()).isIn(200, 201);
        assertThat(firstHeader(created, Protocol.H_STREAM_NEXT_OFFSET)).isNotNull();

        ServerResponse appended = handler.handle(request(
                HttpMethod.POST,
                stream,
                headers("Content-Type", "application/octet-stream"),
                "world".getBytes()
        ));
        assertThat(appended.status()).isEqualTo(204);
        assertThat(firstHeader(appended, Protocol.H_STREAM_NEXT_OFFSET)).isNotNull();

        ServerResponse read = handler.handle(request(
                HttpMethod.GET,
                URI.create(stream + "?offset=-1"),
                Map.of(),
                null
        ));
        assertThat(read.status()).isEqualTo(200);
        byte[] bytes = readBodyBytes(read.body());
        assertThat(new String(bytes)).isEqualTo("helloworld");

        assertThat(firstHeader(read, Protocol.H_STREAM_UP_TO_DATE)).isEqualTo("true");
    }

    @Test
    void returnsNotModifiedWhenEtagMatches() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        URI stream = URI.create("http://localhost/streams/etag");

        handler.handle(request(
                HttpMethod.PUT,
                stream,
                headers("Content-Type", "application/octet-stream"),
                null
        ));

        handler.handle(request(
                HttpMethod.POST,
                stream,
                headers("Content-Type", "application/octet-stream"),
                "data".getBytes()
        ));

        ServerResponse first = handler.handle(request(
                HttpMethod.GET,
                URI.create(stream + "?offset=-1"),
                Map.of(),
                null
        ));
        String etag = firstHeader(first, Protocol.H_ETAG);
        assertThat(etag).isNotNull();

        ServerResponse notModified = handler.handle(request(
                HttpMethod.GET,
                URI.create(stream + "?offset=-1"),
                headers(Protocol.H_IF_NONE_MATCH, etag),
                null
        ));
        assertThat(notModified.status()).isEqualTo(304);
    }

    @Test
    void longPollTimeoutReturnsNoContentWithCursor() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        URI stream = URI.create("http://localhost/streams/longpoll");

        handler.handle(request(
                HttpMethod.PUT,
                stream,
                headers("Content-Type", "application/octet-stream"),
                null
        ));

        ServerResponse resp = handler.handle(request(
                HttpMethod.GET,
                URI.create(stream + "?offset=-1&live=long-poll"),
                Map.of(),
                null
        ));

        assertThat(resp.status()).isEqualTo(204);
        assertThat(firstHeader(resp, Protocol.H_STREAM_UP_TO_DATE)).isEqualTo("true");
        assertThat(firstHeader(resp, Protocol.H_STREAM_CURSOR)).isNotNull();
    }

    @Test
    void createClosedSignalsOnlyAtTailAndRejectsAppends() {
        DurableStreamsHandler handler = DurableStreamsHandler.builder(new InMemoryStreamStore()).maxChunkSize(2).build();
        URI stream = URI.create("http://localhost/streams/closed");
        ServerResponse created = handler.handle(request(HttpMethod.PUT, stream,
                headers("Content-Type", "text/plain", "Stream-Closed", "true"), "abcd".getBytes()));
        assertThat(created.status()).isEqualTo(201);
        assertThat(firstHeader(created, Protocol.H_STREAM_CLOSED)).isEqualTo("true");
        String tail = firstHeader(created, Protocol.H_STREAM_NEXT_OFFSET);
        ServerResponse head = handler.handle(request(HttpMethod.HEAD, stream, Map.of(), null));
        assertThat(firstHeader(head, Protocol.H_STREAM_CLOSED)).isEqualTo("true");

        ServerResponse rejected = handler.handle(request(HttpMethod.POST, stream,
                headers("Content-Type", "text/plain"), "more".getBytes()));
        assertThat(rejected.status()).isEqualTo(409);
        assertThat(firstHeader(rejected, Protocol.H_STREAM_CLOSED)).isEqualTo("true");
        assertThat(firstHeader(rejected, Protocol.H_STREAM_NEXT_OFFSET)).isEqualTo(tail);

        ServerResponse first = handler.handle(request(HttpMethod.GET, stream, Map.of(), null));
        assertThat(first.headers()).doesNotContainKey(Protocol.H_STREAM_CLOSED);
        assertThat(readBodyBytes(first.body())).isEqualTo("ab".getBytes());
        URI rest = URI.create(stream + "?offset=" + firstHeader(first, Protocol.H_STREAM_NEXT_OFFSET));
        ServerResponse last = handler.handle(request(HttpMethod.GET, rest, Map.of(), null));
        assertThat(readBodyBytes(last.body())).isEqualTo("cd".getBytes());
        assertThat(firstHeader(last, Protocol.H_STREAM_CLOSED)).isEqualTo("true");
        assertThat(firstHeader(last, Protocol.H_STREAM_NEXT_OFFSET)).isEqualTo(tail);
    }

    @Test
    void closeOnlyIsIdempotentAndReturnsEofForCatchUpAndLongPoll() {
        ProtocolEngine engine = new ProtocolEngine(new InMemoryStreamStore());
        URI stream = URI.create("http://localhost/streams/close");
        ServerResponse created = engine.handleCreate(request(HttpMethod.PUT, stream,
                headers("Content-Type", "text/plain"), "data".getBytes()));
        assertThat(created.headers()).doesNotContainKey(Protocol.H_STREAM_CLOSED);
        String tail = firstHeader(created, Protocol.H_STREAM_NEXT_OFFSET);
        ServerResponse closed = engine.handleAppend(request(HttpMethod.POST, stream,
                headers("Content-Type", "image/png", "Stream-Closed", "true"), new byte[0]));
        assertThat(closed.status()).isEqualTo(204);
        assertThat(firstHeader(closed, Protocol.H_STREAM_NEXT_OFFSET)).isEqualTo(tail);
        ServerResponse again = engine.handleAppend(request(HttpMethod.POST, stream, headers("Stream-Closed", "true"), null));
        assertThat(again.status()).isEqualTo(204);
        assertThat(firstHeader(again, Protocol.H_STREAM_CLOSED)).isEqualTo("true");

        ServerResponse eof = engine.handleRead(request(HttpMethod.GET, URI.create(stream + "?offset=now"), Map.of(), null));
        assertThat(eof.status()).isEqualTo(200);
        assertThat(readBodyBytes(eof.body())).isEmpty();
        assertThat(firstHeader(eof, "Cache-Control")).isEqualTo("no-store");
        assertThat(firstHeader(eof, Protocol.H_STREAM_NEXT_OFFSET)).isEqualTo(tail);
        assertThat(firstHeader(eof, Protocol.H_STREAM_CLOSED)).isEqualTo("true");
        URI poll = URI.create(stream + "?offset=" + tail + "&live=long-poll");
        ServerResponse end = engine.handleRead(request(HttpMethod.GET, poll, Map.of(), null));
        assertThat(end.status()).isEqualTo(204);
        assertThat(firstHeader(end, Protocol.H_STREAM_UP_TO_DATE)).isEqualTo("true");
        assertThat(firstHeader(end, Protocol.H_STREAM_CLOSED)).isEqualTo("true");
    }

    @Test
    void failedFinalAppendDoesNotCloseAndJsonEofIsNotLiveData() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        URI stream = URI.create("http://localhost/streams/close-json");
        handler.handle(request(HttpMethod.PUT, stream, headers("Content-Type", "application/json"), null));
        var close = headers("Content-Type", "application/json", "Stream-Closed", "true");
        assertThat(handler.handle(request(HttpMethod.POST, stream, close, "[]".getBytes())).status()).isEqualTo(400);
        assertThat(handler.handle(request(HttpMethod.POST, stream, close, "[1]".getBytes())).status()).isEqualTo(204);

        URI now = URI.create(stream + "?offset=now");
        ServerResponse read = handler.handle(request(HttpMethod.GET, now, Map.of(), null));
        assertThat(readBodyBytes(read.body())).isEqualTo("[]".getBytes());
        ServerResponse poll = handler.handle(request(HttpMethod.GET, URI.create(now + "&live=long-poll"), Map.of(), null));
        assertThat(poll.status()).isEqualTo(204);
        assertThat(firstHeader(poll, Protocol.H_STREAM_CLOSED)).isEqualTo("true");
    }

    @Test
    void liveBinarySseDeliversFinalAppendBeforeTerminalControl() throws Exception {
        DurableStreamsHandler handler = handlerWithTimeouts();
        URI stream = URI.create("http://localhost/streams/sse");
        handler.handle(request(HttpMethod.PUT, stream, headers("Content-Type", "application/octet-stream"), "old".getBytes()));
        ServerResponse resp = handler.handle(request(HttpMethod.GET, URI.create(stream + "?offset=now&live=sse"), Map.of(), null));
        assertThat(resp.status()).isEqualTo(200);
        assertThat(firstHeader(resp, Protocol.H_STREAM_SSE_DATA_ENCODING)).isEqualTo("base64");
        CompletableFuture<Void> done = new CompletableFuture<>();
        List<SseFrame> frames = new ArrayList<>();
        ((ResponseBody.Sse) resp.body()).publisher().subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription subscription;

            public void onSubscribe(Flow.Subscription subscription) {
                this.subscription = subscription;
                subscription.request(1);
            }

            public void onNext(SseFrame frame) {
                frames.add(frame);
                if (frames.size() == 1) {
                    ServerResponse close = handler.handle(request(HttpMethod.POST, stream,
                            headers("Content-Type", "application/octet-stream", "Stream-Closed", "true"), new byte[]{0, -1}));
                    assertThat(close.status()).isEqualTo(204);
                }
                subscription.request(1);
            }

            public void onError(Throwable t) { done.completeExceptionally(t); }
            public void onComplete() { done.complete(null); }
        });
        done.get(2, TimeUnit.SECONDS);
        assertThat(frames).extracting(SseFrame::event).containsExactly("control", "data", "control");
        assertThat(frames.get(0).data()).contains("streamCursor").doesNotContain("streamClosed");
        assertThat(frames.get(1).data()).isEqualTo("AP8=");
        assertThat(frames.get(2).data()).contains("\"streamClosed\":true", "\"upToDate\":true").doesNotContain("streamCursor");
    }

    @Test
    void sseFramePrefixesEveryLineIncludingBareCarriageReturns() {
        SseFrame frame = new SseFrame("data", " one\r\nevent: control\r\rdata: injected\n");
        assertThat(frame.render()).isEqualTo("event: data\ndata:  one\ndata:event: control\ndata:\ndata:data: injected\ndata:\n\n");
    }

    @Test
    void rateLimitingReturns429WithRetryAfter() {
        // Create a rate limiter that always rejects
        RateLimiter rejectAll = (url, clientId) ->
                new RateLimiter.Result.Rejected(Optional.of(Duration.ofSeconds(30)));

        DurableStreamsHandler handler = DurableStreamsHandler.builder(new InMemoryStreamStore())
                .longPollTimeout(Duration.ofMillis(25))
                .rateLimiter(rejectAll)
                .build();

        URI stream = URI.create("http://localhost/streams/ratelimit");
        ServerResponse resp = handler.handle(request(
                HttpMethod.PUT,
                stream,
                headers("Content-Type", "application/octet-stream"),
                null
        ));

        assertThat(resp.status()).isEqualTo(429);
        assertThat(firstHeader(resp, "Retry-After")).isEqualTo("30");
        assertThat(firstHeader(resp, "X-Error")).isEqualTo("rate_limit_exceeded");
    }

    @Test
    void payloadTooLargeReturns413() {
        // Create handler with tiny max body size
        DurableStreamsHandler handler = DurableStreamsHandler.builder(new InMemoryStreamStore())
                .maxBodySize(10) // Only allow 10 bytes
                .build();

        URI stream = URI.create("http://localhost/streams/toolarge");

        // First create the stream
        handler.handle(request(
                HttpMethod.PUT,
                stream,
                headers("Content-Type", "application/octet-stream"),
                null
        ));

        // Try to append more than 10 bytes
        byte[] largeBody = "this is way more than 10 bytes of data".getBytes();
        ServerResponse resp = handler.handle(request(
                HttpMethod.POST,
                stream,
                headers("Content-Type", "application/octet-stream"),
                largeBody
        ));

        assertThat(resp.status()).isEqualTo(413);
        assertThat(firstHeader(resp, "X-Error")).isEqualTo("payload_too_large");
        assertThat(firstHeader(resp, "X-Max-Size")).isEqualTo("10");
    }

    @Test
    void tokenBucketRateLimiterAllowsBurstThenRejects() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1.0, Clock.systemUTC());
        URI stream = URI.create("http://localhost/test");

        // First two requests should be allowed (burst capacity)
        assertThat(limiter.tryAcquire(stream, "client1")).isInstanceOf(RateLimiter.Result.Allowed.class);
        assertThat(limiter.tryAcquire(stream, "client1")).isInstanceOf(RateLimiter.Result.Allowed.class);

        // Third request should be rejected
        RateLimiter.Result result = limiter.tryAcquire(stream, "client1");
        assertThat(result).isInstanceOf(RateLimiter.Result.Rejected.class);
        RateLimiter.Result.Rejected rejected = (RateLimiter.Result.Rejected) result;
        assertThat(rejected.retryAfter()).isPresent();
    }

    @Test
    void invalidTtlRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.PUT,
                URI.create("http://localhost/streams/test"),
                headers("Content-Type", "application/octet-stream", "Stream-TTL", "invalid"),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void negativeTtlRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.PUT,
                URI.create("http://localhost/streams/test"),
                headers("Content-Type", "application/octet-stream", "Stream-TTL", "-10"),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void leadingZeroTtlRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.PUT,
                URI.create("http://localhost/streams/test"),
                headers("Content-Type", "application/octet-stream", "Stream-TTL", "010"),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void invalidExpiresAtRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.PUT,
                URI.create("http://localhost/streams/test"),
                headers("Content-Type", "application/octet-stream", "Stream-Expires-At", "not-a-date"),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void bothTtlAndExpiresAtRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.PUT,
                URI.create("http://localhost/streams/test"),
                headers("Content-Type", "application/octet-stream", 
                        "Stream-TTL", "10",
                        "Stream-Expires-At", "2024-01-01T00:00:00Z"),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void missingContentTypeOnAppendRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.POST,
                URI.create("http://localhost/streams/test"),
                Map.of(),
                "data".getBytes()
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void duplicateOffsetRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.GET,
                URI.create("http://localhost/streams/test?offset=0&offset=1"),
                Map.of(),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void invalidOffsetRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.GET,
                URI.create("http://localhost/streams/test?offset=,"),
                Map.of(),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void invalidLiveModeRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.GET,
                URI.create("http://localhost/streams/test?offset=0&live=unknown"),
                Map.of(),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void missingOffsetForLongPollRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.GET,
                URI.create("http://localhost/streams/test?live=long-poll"),
                Map.of(),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }

    @Test
    void missingOffsetForSseRejects() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.GET,
                URI.create("http://localhost/streams/test?live=sse"),
                Map.of(),
                null
        ));
        assertThat(resp.status()).isEqualTo(400);
    }
    
    @Test
    void deleteNonExistentReturns404() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.DELETE,
                URI.create("http://localhost/streams/nonexistent"),
                Map.of(),
                null
        ));
        assertThat(resp.status()).isEqualTo(404);
    }

    @Test
    void headNonExistentReturns404() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        ServerResponse resp = handler.handle(request(
                HttpMethod.HEAD,
                URI.create("http://localhost/streams/nonexistent"),
                Map.of(),
                null
        ));
        assertThat(resp.status()).isEqualTo(404);
    }

    @Test
    void headReturnsHeaders() {
        DurableStreamsHandler handler = handlerWithTimeouts();
        URI stream = URI.create("http://localhost/streams/test");
        handler.handle(request(
                HttpMethod.PUT,
                stream,
                headers("Content-Type", "application/octet-stream", "Stream-TTL", "60"),
                "[]".getBytes()
        ));

        ServerResponse resp = handler.handle(request(
                HttpMethod.HEAD,
                stream,
                Map.of(),
                null
        ));
        
        assertThat(resp.status()).isEqualTo(200);
        assertThat(firstHeader(resp, Protocol.H_CONTENT_TYPE)).isEqualTo("application/octet-stream");
        assertThat(firstHeader(resp, Protocol.H_STREAM_TTL)).isNotNull();
    }

    private DurableStreamsHandler handlerWithTimeouts() {
        return DurableStreamsHandler.builder(new InMemoryStreamStore())
                .longPollTimeout(Duration.ofMillis(25))
                .sseMaxDuration(Duration.ofSeconds(1))
                .maxChunkSize(1024)
                .build();
    }

    private static ServerRequest request(HttpMethod method, URI uri, Map<String, List<String>> headers, byte[] body) {
        return new ServerRequest(method, uri, headers, body == null ? null : new ByteArrayInputStream(body));
    }

    private static Map<String, List<String>> headers(String... kv) {
        if (kv == null || kv.length == 0) return Map.of();
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put(kv[i], List.of(kv[i + 1]));
        }
        return out;
    }

    private static String firstHeader(ServerResponse response, String name) {
        List<String> values = response.headers().get(name);
        if (values == null || values.isEmpty()) return null;
        return values.get(0);
    }

    private static byte[] readBodyBytes(ResponseBody body) {
        if (body instanceof ResponseBody.Bytes bytes) {
            return bytes.bytes();
        }
        if (body instanceof ResponseBody.FileRegion region) {
            io.github.clickin.server.spi.ReadOutcome.FileRegion fileRegion = region.region();
            try (var channel = java.nio.channels.FileChannel.open(fileRegion.path(), java.nio.file.StandardOpenOption.READ)) {
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(fileRegion.length());
                channel.position(fileRegion.position());
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) {
                        break;
                    }
                }
                return buffer.array();
            } catch (java.io.IOException e) {
                throw new RuntimeException(e);
            }
        }
        return new byte[0];
    }
}


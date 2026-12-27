package io.github.clickin.server.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.nCopies;
import static org.assertj.core.api.Assertions.assertThat;

class ProducerRegistryTest {
    private static final URI STREAM = URI.create("http://localhost/streams/producer");
    private final InMemoryStreamStore store = new InMemoryStreamStore();
    private final DurableStreamsHandler handler = new DurableStreamsHandler(store);

    @BeforeEach
    void create() {
        ServerRequest put = new ServerRequest(HttpMethod.PUT, STREAM, Map.of("Content-Type", List.of("text/plain")), null);
        assertThat(handler.handle(put).status()).isEqualTo(201);
    }

    @Test
    void rejectsPartialBlankAndMalformedHeaders() {
        assertThat(post(Map.of("Producer-Id", List.of("p")), "a").status()).isEqualTo(400);
        assertThat(post(producer("", "0", "0"), "a").status()).isEqualTo(400);
        for (String bad : List.of("", "+1", "-1", "1e3", "1abc", "9223372036854775808")) {
            assertThat(post(producer("p", bad, "0"), "a").status()).isEqualTo(400);
            assertThat(post(producer("p", "0", bad), "a").status()).isEqualTo(400);
        }
        assertThat(content()).isEmpty();
    }

    @Test
    void tracksIndependentEpochsAndReportsGaps() {
        ServerResponse firstGap = post(producer("p", "1", "2"), "gap");
        assertThat(firstGap.status()).isEqualTo(409);
        assertThat(firstGap.headers()).containsEntry("Producer-Expected-Seq", List.of("0"))
                .containsEntry("Producer-Received-Seq", List.of("2"));
        assertThat(post(producer("p", "1", "0"), "a").status()).isEqualTo(200);
        assertThat(post(producer("other", "0", "0"), "b").status()).isEqualTo(200);
        ServerResponse gap = post(producer("p", "1", "3"), "gap");
        assertThat(gap.status()).isEqualTo(409);
        assertThat(gap.headers()).containsEntry("Producer-Expected-Seq", List.of("1"))
                .containsEntry("Producer-Received-Seq", List.of("3"));
        assertThat(post(producer("p", "2", "1"), "invalid").status()).isEqualTo(400);
        assertThat(post(producer("p", "2", "0"), "c").status()).isEqualTo(200);
        ServerResponse stale = post(producer("p", "1", "1"), "stale");
        assertThat(stale.status()).isEqualTo(403);
        assertThat(stale.headers()).containsEntry("Producer-Epoch", List.of("2"));
        assertThat(content()).isEqualTo("abc");
    }

    @Test
    void commitsOnlyOnSuccessAndDeduplicatesBeforeStreamSeq() {
        var first = producer("p", "0", "0");
        first.put("Stream-Seq", List.of("001"));
        assertThat(post(first, "").status()).isEqualTo(400);
        ServerResponse accepted = post(first, "a");
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.headers()).containsKey("Stream-Next-Offset").containsEntry("Producer-Seq", List.of("0"));
        var next = producer("p", "0", "1");
        next.put("Stream-Seq", List.of("001"));
        assertThat(post(next, "conflict").status()).isEqualTo(409);
        next.put("Stream-Seq", List.of("002"));
        assertThat(post(next, "b").status()).isEqualTo(200);
        ServerResponse retry = post(first, "retry");
        assertThat(retry.status()).isEqualTo(204);
        assertThat(retry.headers()).containsEntry("Producer-Seq", List.of("1")).containsEntry("Producer-Epoch", List.of("0"));
        assertThat(content()).isEqualTo("ab");
    }

    @Test
    void invalidJsonDoesNotConsumeTheSequenceOnAnotherStream() {
        var headers = producer("p", "0", "0");
        assertThat(post(headers, "a").status()).isEqualTo(200);
        URI json = STREAM.resolve("json");
        var type = List.of("application/json");
        assertThat(handler.handle(new ServerRequest(HttpMethod.PUT, json, Map.of("Content-Type", type), null)).status()).isEqualTo(201);
        headers.put("Content-Type", type);
        for (String bad : List.of("{ invalid json }", "[]")) {
            assertThat(handler.handle(append(json, headers, bad)).status()).isEqualTo(400);
        }
        assertThat(handler.handle(append(json, headers, "{\"id\":1}")).status()).isEqualTo(200);
        assertThat(handler.handle(append(json, headers, "{\"id\":2}")).status()).isEqualTo(204);
        assertThat(content()).isEqualTo("a");
    }

    @Test
    void onlyTheClosingTupleCanRetryTheFinalAppend() {
        var close = producer("p", "1", "0");
        close.put("Stream-Closed", List.of("true"));
        ServerResponse accepted = post(close, "final");
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.headers()).containsEntry("Stream-Closed", List.of("true"));
        ServerResponse retry = post(close, "different");
        assertThat(retry.status()).isEqualTo(204);
        assertThat(retry.headers()).containsEntry("Stream-Closed", List.of("true"))
                .containsEntry("Stream-Next-Offset", accepted.headers().get("Stream-Next-Offset"));
        assertThat(post(producer("other", "0", "0"), "x").status()).isEqualTo(409);
        assertThat(post(producer("p", "1", "1"), "x").status()).isEqualTo(409);
        ServerResponse stale = post(producer("p", "0", "1"), "x");
        assertThat(stale.status()).isEqualTo(403);
        assertThat(stale.headers()).containsEntry("Producer-Epoch", List.of("1"));
        assertThat(content()).isEqualTo("final");
    }

    @Test
    void closeOnlyAdvancesAndAcknowledgesTheProducerWithoutContentType() {
        assertThat(post(producer("p", "0", "0"), "a").status()).isEqualTo(200);
        var close = producer("p", "0", "1");
        close.put("Stream-Closed", List.of("true"));
        ServerResponse accepted = post(close, null);
        assertThat(accepted.status()).isEqualTo(204);
        assertThat(accepted.headers()).containsEntry("Stream-Closed", List.of("true"))
                .containsEntry("Producer-Epoch", List.of("0")).containsEntry("Producer-Seq", List.of("1"));
        assertThat(post(close, "").status()).isEqualTo(204);
        close.put("Producer-Id", List.of("other"));
        assertThat(post(close, null).status()).isEqualTo(409);
    }

    @Test
    void replacingTheStreamAtTheSameUrlResetsProducerState() {
        var first = producer("p", "0", "0");
        assertThat(post(first, "a").status()).isEqualTo(200);
        assertThat(store.delete(STREAM)).isTrue(); // Bypass handler cleanup, as on expiry.
        create();
        assertThat(post(first, "b").status()).isEqualTo(200);
        assertThat(handler.handle(new ServerRequest(HttpMethod.DELETE, STREAM, Map.of(), null)).status()).isEqualTo(204);
        assertThat(post(first, "missing").status()).isEqualTo(404);
        create();
        assertThat(post(first, "c").status()).isEqualTo(200);
        assertThat(content()).isEqualTo("c");
    }

    @Test
    void concurrentRetriesAcrossHandlersAppendOnce() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        var barrier = new CyclicBarrier(4);
        Callable<Integer> append = () -> {
            var otherHandler = new DurableStreamsHandler(store);
            var headers = producer("p", "0", "0");
            headers.put("Content-Type", List.of("text/plain"));
            barrier.await(5, TimeUnit.SECONDS);
            return otherHandler.handle(append(STREAM, headers, "a")).status();
        };
        try {
            var results = executor.invokeAll(nCopies(4, append), 10, TimeUnit.SECONDS);
            int accepted = 0;
            for (var result : results) {
                if (result.get() == 200) accepted++;
                else assertThat(result.get()).isEqualTo(204);
            }
            assertThat(accepted).isOne();
            assertThat(content()).isEqualTo("a");
        } finally {
            executor.shutdownNow();
        }
    }

    private static Map<String, List<String>> producer(String id, String epoch, String seq) {
        return new HashMap<>(Map.of("Producer-Id", List.of(id), "producer-epoch", List.of(epoch), "Producer-Seq", List.of(seq)));
    }

    private ServerResponse post(Map<String, List<String>> headers, String body) {
        var requestHeaders = new HashMap<>(headers);
        if (body != null) requestHeaders.put("Content-Type", List.of("text/plain"));
        return handler.handle(append(STREAM, requestHeaders, body));
    }

    private static ServerRequest append(URI url, Map<String, List<String>> headers, String body) {
        return new ServerRequest(HttpMethod.POST, url, headers,
                body == null ? null : new ByteArrayInputStream(body.getBytes(UTF_8)));
    }

    private String content() {
        ServerResponse read = handler.handle(new ServerRequest(HttpMethod.GET, STREAM, Map.of(), null));
        return new String(((ResponseBody.Bytes) read.body()).bytes(), UTF_8);
    }
}

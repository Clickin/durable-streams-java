package io.github.clickin.server.core;

import io.github.clickin.core.Headers;
import io.github.clickin.core.Protocol;
import io.github.clickin.server.spi.StreamStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;

import static io.github.clickin.server.core.HttpMethod.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class ForksTest {
    private static final String FROM = "Stream-Forked-From";
    private static final String OFFSET = "Stream-Fork-Offset";
    private static final String SUB = "Stream-Fork-Sub-Offset";
    private static final String START = "0000000000000000_0000000000000000";
    private DurableStreamsHandler handler = new DurableStreamsHandler(new InMemoryStreamStore());

    @Test
    void inheritsOnlyTheSelectedPrefixAndAllowsIndependentWrites() throws IOException {
        String anchor = tail(send(PUT, "/a", "first", "Content-Type", "text/plain"));
        send(POST, "/a", "second", "Content-Type", "text/plain", "Stream-Closed", "true");
        ServerResponse created = send(PUT, "/b", "!", FROM, "/a", OFFSET, anchor, SUB, "3");
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.headers()).doesNotContainKeys(FROM, OFFSET, SUB, "Stream-Closed");
        assertThat(read("/b")).isEqualTo("firstsec!");
        assertThat(read("/b?offset=" + tail(created))).isEmpty();
        assertThat(send(POST, "/b", "?", "Content-Type", "text/plain").status()).isEqualTo(204);
        assertThat(read("/b?offset=" + anchor)).isEqualTo("sec!?");
        assertThat(read("/a")).isEqualTo("firstsecond");
    }

    @Test
    void rejectsInvalidForksWithoutReservingEitherName() {
        send(PUT, "/a", "abc");
        assertThat(send(PUT, "/b", null, FROM, "/missing").status()).isEqualTo(404);
        assertThat(send(PUT, "/b", null, FROM, "//other/a").status()).isEqualTo(400);
        assertThat(send(PUT, "/b", null, FROM, "/a", "Content-Type", "text/plain").status()).isEqualTo(409);
        assertThat(send(PUT, "/b", null, SUB, "0").status()).isEqualTo(400);
        assertThat(send(PUT, "/b", null, FROM, "/a", SUB, "1").status()).isEqualTo(400);
        for (String offset : List.of("", "0", "+000000000001", "-2", "bogus", "zzzzzzzzzzzzz", LexiLong.encode(4))) {
            assertThat(send(PUT, "/b", null, FROM, "/a", OFFSET, offset).status()).isEqualTo(400);
        }
        for (String sub : List.of("-1", "00", "1.5", "+1", "4", "9223372036854775808")) {
            assertThat(send(PUT, "/b", null, FROM, "/a", OFFSET, START, SUB, sub).status()).isEqualTo(400);
        }
        assertThat(send(HEAD, "/b", null).status()).isEqualTo(404);
        assertThat(send(DELETE, "/a", null).status()).isEqualTo(204);
        assertThat(send(HEAD, "/a", null).status()).isEqualTo(404);
    }

    @Test
    void retriesAreIdempotentAndOnlyTheLastDescendantReleasesDeletedAncestors() throws IOException {
        var store = new InMemoryStreamStore();
        handler = new DurableStreamsHandler(store);
        send(PUT, "/a", "abc");
        send(PUT, "/b", "def", FROM, "/a");
        send(PUT, "/c", null, FROM, "/b");
        send(PUT, "/d", null, FROM, "/b", OFFSET, START);
        handler = new DurableStreamsHandler(store);
        assertThat(send(PUT, "/d", null, FROM, "/b", OFFSET, START, SUB, "0").status()).isEqualTo(200);
        assertThat(send(PUT, "/d", null, FROM, "/b", OFFSET, START, SUB, "1").status()).isEqualTo(409);
        send(DELETE, "/a", null);
        send(DELETE, "/b", null);
        send(DELETE, "/d", null);
        for (HttpMethod method : List.of(HEAD, GET, POST, DELETE)) {
            assertThat(send(method, "/a", null).status()).isEqualTo(410);
        }
        assertThat(send(PUT, "/a", null).status()).isEqualTo(409);
        assertThat(send(PUT, "/e", null, FROM, "/b").status()).isEqualTo(409);
        assertThat(read("/c")).isEqualTo("abcdef");
        assertThat(send(DELETE, "/c", null).status()).isEqualTo(204);
        assertThat(send(HEAD, "/b", null).status()).isEqualTo(404);
        assertThat(send(PUT, "/a", null).status()).isEqualTo(201);
    }

    @Test
    void jsonSubOffsetsCountFlattenedMessagesInBothStores(@TempDir Path dir) throws Exception {
        jsonFork(new InMemoryStreamStore());
        try (var fileStore = new BlockingFileStreamStore(dir)) {
            jsonFork(fileStore);
        }
    }

    private void jsonFork(StreamStore store) throws IOException {
        handler = new DurableStreamsHandler(store);
        String anchor = tail(send(PUT, "/a", "[1,2]", "Content-Type", "application/json"));
        send(POST, "/a", "[[3],4,5]", "Content-Type", "application/json");
        assertThat(send(PUT, "/b", "[6,7]", FROM, "/a", OFFSET, anchor, SUB, "2").status()).isEqualTo(201);
        assertThat(read("/b")).isEqualTo("[1,2,[3],4,6,7]");
        assertThat(send(PUT, "/c", null, FROM, "/a", OFFSET, anchor, SUB, "4").status()).isEqualTo(400);
        assertThat(send(PUT, "/c", null, FROM, "/b", OFFSET, START, SUB, "2").status()).isEqualTo(201);
        assertThat(read("/c")).isEqualTo("[1,2]");
    }

    @Test
    void fileForkRetainsEncodedJsonAcrossBufferBoundaries(@TempDir Path dir) throws Exception {
        try (var store = new BlockingFileStreamStore(dir)) {
            handler = new DurableStreamsHandler(store);
            String large = "\"" + "x".repeat(9000) + "\"";
            send(PUT, "/a", "[" + large + ",null,42]", "Content-Type", "application/json");
            assertThat(send(PUT, "/b", null, FROM, "/a", OFFSET, LexiLong.encode(100)).status()).isEqualTo(400);
            assertThat(send(PUT, "/b", "[true]", FROM, "/a", OFFSET, START, SUB, "2").status()).isEqualTo(201);
            assertThat(read("/b")).isEqualTo("[" + large + ",null,true]");
            assertThat(read("/a")).isEqualTo("[" + large + ",null,42]");
        }
    }

    @Test
    void streamsMultipleFileRegionsAndStopsAtTheRequestedBoundary(@TempDir Path dir) throws IOException {
        try (var store = new BlockingFileStreamStore(dir)) {
            handler = new DurableStreamsHandler(store);
            int chunkSize = 1024 * 1024;
            send(PUT, "/a", "a".repeat(chunkSize) + "bcde");
            ServerResponse fork = send(PUT, "/b", "!", FROM, "/a", OFFSET, LexiLong.encode(chunkSize + 2));
            assertThat(fork.status()).isEqualTo(201);
            assertThat(tail(fork)).isEqualTo(LexiLong.encode(chunkSize + 3));
            assertThat(read("/b?offset=" + LexiLong.encode(chunkSize - 1))).isEqualTo("abc!");
        }
    }

    @Test
    void persistedLineageSurvivesRestartAndExpiresIndependently(@TempDir Path dir) throws IOException {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        try (var store = new BlockingFileStreamStore(dir, Clock.fixed(now, ZoneOffset.UTC))) {
            handler = new DurableStreamsHandler(store);
            send(PUT, "/a", "payload", "Stream-TTL", "1");
            send(PUT, "/b", null, FROM, "/a", "Stream-TTL", "5");
            send(PUT, "/c", null, FROM, "/a");
        }
        try (var store = new BlockingFileStreamStore(dir, Clock.fixed(now.plusSeconds(2), ZoneOffset.UTC))) {
            handler = new DurableStreamsHandler(store);
            assertThat(send(HEAD, "/c", null).status()).isEqualTo(404);
            assertThat(send(HEAD, "/a", null).status()).isEqualTo(410);
            assertThat(read("/b")).isEqualTo("payload");
        }
        try (var store = new BlockingFileStreamStore(dir, Clock.fixed(now.plusSeconds(10), ZoneOffset.UTC))) {
            handler = new DurableStreamsHandler(store);
            assertThat(send(HEAD, "/a", null).status()).isEqualTo(404);
            assertThat(send(PUT, "/a", null).status()).isEqualTo(201);
        }
    }

    private ServerResponse send(HttpMethod method, String path, String body, String... headers) {
        var values = new HashMap<String, List<String>>();
        for (int i = 0; i < headers.length; i += 2) values.put(headers[i], List.of(headers[i + 1]));
        return handler.handle(new ServerRequest(method, URI.create("http://localhost" + path), values,
                body == null ? null : new ByteArrayInputStream(body.getBytes(UTF_8))));
    }

    private static String tail(ServerResponse response) {
        return Headers.firstValue(response.headers(), Protocol.H_STREAM_NEXT_OFFSET).orElseThrow();
    }

    private String read(String path) throws IOException {
        ServerResponse response = send(GET, path, null);
        assertThat(response.status()).isEqualTo(200);
        if (response.body() instanceof ResponseBody.FileRegion file) {
            try (var input = Files.newInputStream(file.region().path())) {
                input.skipNBytes(file.region().position());
                return new String(input.readNBytes(file.region().length()), UTF_8);
            }
        }
        return new String(((ResponseBody.Bytes) response.body()).bytes(), UTF_8);
    }
}

package io.github.clickin.json.jackson;

import io.github.clickin.server.spi.StreamCodec;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class JacksonJsonStreamCodecTest {
    private final JacksonJsonStreamCodec codec = JacksonJsonStreamCodec.INSTANCE;
    private final StreamCodec.State state = codec.createEmpty();

    @Test
    void flattensOnlyTheOuterArrayAndPagesByMessage() throws Exception {
        codec.applyInitial(state, body("[ { \"key\": 1 }, [2,3] ]"));
        codec.append(state, body("[[],true,\"한😀,]\\\"\\n\"]"));
        codec.append(state, body("null"));
        assertEquals(6, codec.size(state));
        assertChunk(-1, 2, "[{\"key\":1},[2,3]]", 2, false);
        assertChunk(1, 3, "[[2,3],[],true]", 4, false);
        assertChunk(4, Integer.MAX_VALUE, "[\"한😀,]\\\"\\n\",null]", 6, true);
        assertChunk(2, 0, "[]", 2, false);
        assertChunk(2, -1, "[]", 2, false);
        assertChunk(Long.MAX_VALUE, 1, "[]", 6, true);
    }

    @Test
    void emptyBodiesAndEmptyArraysAreAllowedOnlyOnPut() throws Exception {
        codec.applyInitial(state, null);
        assertThrows(IllegalArgumentException.class, () -> codec.append(state, null));
        for (String empty : List.of("", " \n", "[]")) {
            codec.applyInitial(state, body(empty));
            assertThrows(IllegalArgumentException.class, () -> codec.append(state, body(empty)));
        }
        assertChunk(0, 1, "[]", 0, true);
    }

    @Test
    void rejectsInvalidBodiesWithoutPublishingPartialMessages() throws Exception {
        codec.applyInitial(state, body("42"));
        for (String invalid : List.of("bad", "[1,2,", "{\"x\":}", "[1] true", "null {}")) {
            assertThrows(IllegalArgumentException.class, () -> codec.applyInitial(state, body(invalid)));
            assertThrows(IllegalArgumentException.class, () -> codec.append(state, body(invalid)));
        }
        assertChunk(0, 10, "[42]", 1, true);
    }

    @Test
    void readsDoNotShareStorageWithTheCaller() throws Exception {
        byte[] source = "{\"n\":1}".getBytes(UTF_8);
        codec.append(state, new ByteArrayInputStream(source) {
            @Override public void close() { fail("caller owns the input stream"); }
        });
        source[5] = '2';
        codec.read(state, 0, 1).body()[6] = '3';
        assertChunk(0, 1, "[{\"n\":1}]", 1, true);
    }

    @Test
    void propagatesInputFailures() {
        InputStream broken = new InputStream() {
            @Override public int read() throws IOException { throw new IOException("disconnected"); }
        };
        assertThrows(IOException.class, () -> codec.append(state, broken));
        assertEquals(0, codec.size(state));
    }

    private static InputStream body(String json) {
        return new ByteArrayInputStream(json.getBytes(UTF_8));
    }

    private void assertChunk(long start, int limit, String expected, long next, boolean upToDate) throws Exception {
        StreamCodec.ReadChunk chunk = codec.read(state, start, limit);
        assertEquals(expected, new String(chunk.body(), UTF_8));
        assertEquals(next, chunk.nextPosition());
        assertEquals(upToDate, chunk.upToDate());
    }
}

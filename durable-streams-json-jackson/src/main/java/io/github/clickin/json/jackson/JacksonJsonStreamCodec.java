package io.github.clickin.json.jackson;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.clickin.server.spi.StreamCodec;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * JSON codec for {@code application/json} using Jackson.
 *
 * <p>Use {@link #INSTANCE} for GraalVM native-image friendly registration:
 * <pre>{@code
 * StreamCodecRegistry registry = StreamCodecRegistry.builder()
 *     .register(JacksonJsonStreamCodec.INSTANCE)
 *     .build();
 * }</pre>
 *
 * <p>Protocol behavior:
 * <ul>
 *   <li>GET returns a JSON array (possibly empty)</li>
 *   <li>POST body:
 *     <ul>
 *       <li>If body is a JSON array, it is flattened exactly 1 level (each element is appended)</li>
 *       <li>If body is a single JSON value, it is appended as one message</li>
 *       <li>Empty array is rejected</li>
 *     </ul>
 *   </li>
 *   <li>PUT may accept empty array to create an empty stream</li>
 * </ul>
 */
public final class JacksonJsonStreamCodec implements StreamCodec {

    /**
     * Singleton instance for explicit registration (GraalVM native-image friendly).
     */
    public static final JacksonJsonStreamCodec INSTANCE = new JacksonJsonStreamCodec();

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .build();

    @Override
    public String contentType() {
        return "application/json";
    }

    @Override
    public State createEmpty() {
        return new StateImpl();
    }

    @Override
    public void applyInitial(State state, InputStream body) throws IOException {
        ingest(state, body, true);
    }

    @Override
    public void append(State state, InputStream body) throws IOException {
        ingest(state, body, false);
    }

    private static void ingest(State state, InputStream body, boolean allowEmpty) throws IOException {
        Objects.requireNonNull(state, "state");
        JsonNode node;
        try {
            node = body == null ? null : MAPPER.readTree(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("invalid json", e);
        }
        if (node == null || node.isMissingNode()) {
            if (allowEmpty) return;
            throw new IllegalArgumentException("empty body");
        }

        List<byte[]> messages = ((StateImpl) state).messages;
        if (!node.isArray()) {
            messages.add(MAPPER.writeValueAsBytes(node));
            return;
        }
        if (node.isEmpty() && !allowEmpty) throw new IllegalArgumentException("empty JSON array not allowed");

        // Publish a batch only after every message has been encoded successfully.
        List<byte[]> batch = new ArrayList<>(node.size());
        for (JsonNode element : node) batch.add(MAPPER.writeValueAsBytes(element));
        messages.addAll(batch);
    }

    @Override
    public ReadChunk read(State state, long start, int limit) {
        Objects.requireNonNull(state, "state");
        List<byte[]> messages = ((StateImpl) state).messages;
        int from = (int) Math.min(messages.size(), Math.max(0, start));
        int end = from + Math.min(messages.size() - from, Math.max(0, limit));

        int length = 2 + Math.max(0, end - from - 1); // brackets and commas
        for (int i = from; i < end; i++) length = Math.addExact(length, messages.get(i).length);
        byte[] body = new byte[length];
        int pos = 0;
        body[pos++] = '[';
        for (int i = from; i < end; i++) {
            if (i > from) body[pos++] = ',';
            byte[] message = messages.get(i);
            System.arraycopy(message, 0, body, pos, message.length);
            pos += message.length;
        }
        body[pos] = ']';
        return new ReadChunk(body, end, end == messages.size());
    }

    @Override
    public long size(State state) {
        return ((StateImpl) state).messages.size();
    }

    private static final class StateImpl implements StreamCodec.State {
        private final List<byte[]> messages = new ArrayList<>();
    }
}

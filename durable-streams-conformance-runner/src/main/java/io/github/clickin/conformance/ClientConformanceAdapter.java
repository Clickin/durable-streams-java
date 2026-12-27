package io.github.clickin.conformance;

import io.github.clickin.client.AppendRequest;
import io.github.clickin.client.AppendResult;
import io.github.clickin.client.CreateRequest;
import io.github.clickin.client.CreateResult;
import io.github.clickin.client.DurableStreamsClient;
import io.github.clickin.client.HeadResult;
import io.github.clickin.client.LiveLongPollRequest;
import io.github.clickin.client.LiveSseRequest;
import io.github.clickin.client.ReadRequest;
import io.github.clickin.client.ReadResult;
import io.github.clickin.core.Offset;
import io.github.clickin.core.Protocol;
import io.github.clickin.core.StreamEvent;
import io.github.clickin.json.jackson.JacksonJsonCodec;
import io.github.clickin.json.spi.JsonCodec;
import io.github.clickin.json.spi.JsonException;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class ClientConformanceAdapter {
    private static final JsonCodec JSON = new JacksonJsonCodec();
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";
    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final int DEFAULT_MAX_CHUNKS = 100;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 100L;

    private final DurableStreamsClient client;
    private final Map<String, String> contentTypes = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<ProducerKey, ProducerState> producers = new LinkedHashMap<>();
    private volatile String serverUrl;

    private record ProducerKey(String path, String id, long epoch) {}
    private record ProducerState(long epoch, long seq) {}

    public ClientConformanceAdapter(DurableStreamsClient client) {
        this.client = client;
    }

    public static void main(String[] args) throws Exception {
        new ClientConformanceAdapter(DurableStreamsClient.create()).run();
    }

    private void run() throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        java.io.PrintStream utf8Out = new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8);
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }

            String commandType = null;
            Map<String, Object> result;
            try {
                Map<String, Object> command = readCommand(line);
                commandType = text(command, "type");
                result = handleCommand(command);
            } catch (Exception e) {
                result = errorNode(commandType == null ? "init" : commandType, null, "PARSE_ERROR",
                        "Failed to parse command: " + e.getMessage());
            }

            // Node's line reader also treats U+2028 and U+2029 as line breaks.
            utf8Out.println(JSON.writeString(result).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029"));

            if ("shutdown".equals(commandType)) {
                break;
            }
        }
    }

    private Map<String, Object> readCommand(String json) throws JsonException {
        @SuppressWarnings("unchecked")
        Map<String, Object> command = JSON.readValue(json, Map.class);
        if (command == null) {
            return Map.of();
        }
        return command;
    }

    private Map<String, Object> handleCommand(Map<String, Object> command) {
        String type = text(command, "type");
        if (type == null) {
            return errorNode("init", null, "PARSE_ERROR", "Missing command type");
        }

        try {
            return switch (type) {
                case "init" -> handleInit(command);
                case "create" -> handleCreate(command);
                case "connect" -> handleConnect(command);
                case "append", "close", "idempotent-append", "idempotent-append-batch", "idempotent-close",
                     "idempotent-detach" -> handleAppend(command);
                case "validate" -> handleValidate(command);
                case "read" -> handleRead(command);
                case "head" -> handleHead(command);
                case "delete" -> handleDelete(command);
                case "shutdown" -> successNode("shutdown");
                case "set-dynamic-header", "set-dynamic-param", "clear-dynamic", "benchmark" ->
                        errorNode(type, null, "NOT_SUPPORTED", "Operation not supported");
                default -> errorNode(type, null, "NOT_SUPPORTED", "Unknown command type: " + type);
            };
        } catch (Exception e) {
            return errorFromException(type, e);
        }
    }

    private Map<String, Object> handleInit(Map<String, Object> command) {
        this.serverUrl = text(command, "serverUrl");
        contentTypes.clear();
        producers.clear();

        Map<String, Object> result = successNode("init");
        result.put("clientName", "durable-streams-java-jdk");
        result.put("clientVersion", "dev");

        Map<String, Object> features = new LinkedHashMap<>();
        features.put("batching", false);
        features.put("sse", true);
        features.put("longPoll", true);
        features.put("streaming", true);
        features.put("dynamicHeaders", false);
        features.put("strictZeroValidation", true);
        result.put("features", features);

        return result;
    }

    private Map<String, Object> handleCreate(Map<String, Object> command) throws Exception {
        String path = require(command, "path");
        URI uri = resolveStreamUri(path);
        String contentType = text(command, "contentType");
        if (contentType == null || contentType.isBlank()) {
            contentType = DEFAULT_CONTENT_TYPE;
        }

        Map<String, String> headers = mergeHeaders(mapValue(command, "headers"));
        Long ttlSeconds = longValue(command, "ttlSeconds");
        if (ttlSeconds != null) {
            headers.put(Protocol.H_STREAM_TTL, ttlSeconds.toString());
        }
        String expiresAt = text(command, "expiresAt");
        if (expiresAt != null && !expiresAt.isBlank()) {
            headers.put(Protocol.H_STREAM_EXPIRES_AT, expiresAt);
        }

        if (booleanValue(command, "closed")) {
            headers.put(Protocol.H_STREAM_CLOSED, Protocol.BOOL_TRUE);
        }
        CreateRequest request = new CreateRequest(uri, contentType, headers,
                command.containsKey("data") ? new ByteArrayInputStream(decodeBody(command)) : null);
        CreateResult result = client.create(request);

        if (result.status() >= 400) {
            return errorForStatus("create", result.status(), command);
        }

        contentTypes.put(path, contentType);

        Map<String, Object> out = successNode("create");
        out.put("status", result.status());
        if (result.nextOffset() != null) {
            out.put("offset", result.nextOffset().value());
        }
        return out;
    }

    private Map<String, Object> handleConnect(Map<String, Object> command) throws Exception {
        String path = require(command, "path");
        URI uri = resolveStreamUri(path);

        HeadResult head = client.head(uri);
        if (head.status() >= 400) {
            return errorForStatus("connect", head.status(), command);
        }

        if (head.contentType() != null) {
            contentTypes.put(path, head.contentType());
        }

        Map<String, Object> out = successNode("connect");
        out.put("status", 200);
        if (head.nextOffset() != null) {
            out.put("offset", head.nextOffset().value());
        }
        return out;
    }

    private static Map<String, Object> handleValidate(Map<String, Object> command) {
        Map<String, Object> target = mapValue(command, "target");
        if (!"idempotent-producer".equals(text(target, "target"))) {
            return errorNode("validate", null, "NOT_SUPPORTED", "Unknown validation target");
        }
        String error = producerError(target);
        return error == null ? successNode("validate") : errorNode("validate", null, "INVALID_ARGUMENT", error);
    }

    private static String producerError(Map<String, Object> options) {
        String id = text(options, "producerId");
        if (id == null || id.isBlank()) return "producerId must not be empty";
        Long epoch = longValue(options, "epoch");
        if (epoch != null && epoch < 0) return "epoch must not be negative";
        Long limit = longValue(options, "maxBatchBytes");
        if (limit != null && limit <= 0) return "maxBatchBytes must be positive";
        return null;
    }

    private Map<String, Object> handleAppend(Map<String, Object> command) throws Exception {
        String type = require(command, "type");
        String path = require(command, "path");
        URI uri = resolveStreamUri(path);
        boolean close = "close".equals(type) || "idempotent-close".equals(type);
        boolean batch = "idempotent-append-batch".equals(type);
        ProducerKey key = null;
        ProducerState producer = null;
        if (type.startsWith("idempotent-")) {
            String error = producerError(command);
            if (error != null) return errorNode(type, null, "INVALID_ARGUMENT", error);
            Long epoch = longValue(command, "epoch");
            key = new ProducerKey(path, require(command, "producerId"), epoch == null ? 0 : epoch);
            if ("idempotent-detach".equals(type)) {
                producers.remove(key);
                return Map.of("type", type, "success", true, "status", 200);
            }
            // Batch commands use a fresh producer so replaying a batch reuses the same tuple.
            producer = new ProducerState(key.epoch(), 0);
            if (!batch) producer = producers.getOrDefault(key, producer);
        }

        String contentType = text(command, "contentType");
        if (contentType == null) contentType = contentTypes.get(path);
        if (contentType == null) contentType = resolveContentTypeFallback(uri, path);
        Map<String, String> headers = mergeHeaders(mapValue(command, "headers"));
        Long seq = longValue(command, "seq");
        if (seq != null) headers.put(Protocol.H_STREAM_SEQ, seq.toString());
        if (close) headers.put(Protocol.H_STREAM_CLOSED, Protocol.BOOL_TRUE);

        byte[] body = producer != null && (batch || command.containsKey("data"))
                ? producerBody(command, contentType) : decodeBody(command);
        AppendResult result;
        if (producer == null) {
            result = append(uri, contentType, headers, body);
        } else {
            headers.put("Producer-Id", key.id());
            result = appendWithProducer(uri, contentType, headers, body, producer);
            if (result.status() == 403 && booleanValue(command, "autoClaim") && result.producerEpoch() != null) {
                producer = new ProducerState(Math.incrementExact(result.producerEpoch()), 0);
                result = appendWithProducer(uri, contentType, headers, body, producer);
            }
            if (result.status() < 300 && !batch) {
                // Retain the closing tuple for idempotent retries of close, including its final body.
                producers.put(key, close ? producer : new ProducerState(producer.epoch(), producer.seq() + 1));
            }
        }
        if (result.status() == 409 && result.streamClosed()) {
            return errorNode(type, 409, "STREAM_CLOSED", "Stream is closed: " + path);
        }
        if (result.status() >= 400) return errorForStatus(type, result.status(), command);

        Map<String, Object> out = successNode(type);
        out.put("status", normalizeSuccessStatus(result.status()));
        if (result.nextOffset() != null) {
            out.put(close ? "finalOffset" : "offset", result.nextOffset().value());
        }
        if (result.producerSeq() != null) out.put("producerSeq", result.producerSeq());
        if (producer != null && !close) out.put("duplicate", result.status() == 204);
        return out;
    }

    private AppendResult appendWithProducer(URI uri, String contentType, Map<String, String> headers, byte[] body,
                                            ProducerState producer) throws Exception {
        headers.put("Producer-Epoch", Long.toString(producer.epoch()));
        headers.put("Producer-Seq", Long.toString(producer.seq()));
        return append(uri, contentType, headers, body);
    }

    private AppendResult append(URI uri, String contentType, Map<String, String> headers, byte[] body) throws Exception {
        return executeWithRetries(
                () -> client.append(new AppendRequest(uri, contentType, headers, new ByteArrayInputStream(body))),
                AppendResult::status, false);
    }

    private static byte[] producerBody(Map<String, Object> command, String contentType) throws JsonException {
        List<?> items = command.get("items") instanceof List<?> batch ? batch : List.of(command.get("data"));
        if (contentType.contains("application/json")) {
            List<Object> values = new ArrayList<>();
            for (Object item : items) values.add(JSON.readValue((String) item, Object.class));
            return JSON.writeBytes(values);
        }
        StringBuilder data = new StringBuilder();
        for (Object item : items) data.append((String) item);
        return data.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, Object> handleRead(Map<String, Object> command) throws Exception {
        String path = require(command, "path");
        URI uri = resolveStreamUri(path);

        Offset offset;
        try {
            offset = parseOffset(text(command, "offset"));
        } catch (IllegalArgumentException e) {
            return errorNode("read", 400, "INVALID_OFFSET", e.getMessage());
        }

        String live = text(command, "live");
        int timeoutMs = intValue(command, "timeoutMs", DEFAULT_TIMEOUT_MS);
        int maxChunks = intValue(command, "maxChunks", DEFAULT_MAX_CHUNKS);
        boolean waitForUpToDate = booleanValue(command, "waitForUpToDate");

        if ("long-poll".equals(live)) {
            return readLive(uri, offset, false, timeoutMs, maxChunks, waitForUpToDate || !command.containsKey("maxChunks"));
        }
        if ("sse".equals(live)) {
            return readLive(uri, offset, true, timeoutMs, maxChunks, waitForUpToDate);
        }
        return readCatchUp(uri, offset, command);
    }

    private Map<String, Object> readCatchUp(URI uri, Offset offset, Map<String, Object> command) throws Exception {
        ReadRequest request = new ReadRequest(uri, offset, null);
        ReadResult result = executeWithRetries(() -> client.readCatchUp(request), ReadResult::status, true);

        if (result.status() >= 400) {
            return errorForStatus("read", result.status(), command);
        }

        Map<String, Object> out = successNode("read");
        out.put("status", 200);
        List<Map<String, Object>> chunks = new ArrayList<>();
        out.put("chunks", chunks);

        byte[] body = result.body();
        if (body != null && body.length > 0) {
            if (result.contentType() != null && result.contentType().contains("application/json")) {
                JSON.readList(body, Object.class);
            }
            Map<String, Object> chunk = new LinkedHashMap<>();
            chunk.put("data", new String(body, StandardCharsets.UTF_8));
            if (result.nextOffset() != null) {
                chunk.put("offset", result.nextOffset().value());
            }
            chunks.add(chunk);
        }

        if (result.nextOffset() != null) {
            out.put("offset", result.nextOffset().value());
        }
        out.put("upToDate", result.upToDate());
        out.put("streamClosed", result.streamClosed());
        return out;
    }

    private Map<String, Object> readLive(
            URI uri,
            Offset offset,
            boolean sse,
            int timeoutMs,
            int maxChunks,
            boolean waitForUpToDate
    ) throws Exception {
        LiveReadState state = new LiveReadState(maxChunks, waitForUpToDate);

        Flow.Publisher<StreamEvent> publisher = sse
                ? client.subscribeSse(new LiveSseRequest(uri, offset))
                : client.subscribeLongPoll(new LiveLongPollRequest(uri, offset, null, Duration.ofMillis(timeoutMs)));

        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                state.subscription = subscription;
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamEvent item) {
                if (state.finished.get()) {
                    return;
                }

                if (item instanceof StreamEvent.Data data) {
                    // Allow the final chunk's control and completion signals through before stopping.
                    if (state.chunks.size() >= state.maxChunks) {
                        state.finish();
                        return;
                    }
                    String payload = decodeUtf8(data.bytes());
                    state.chunks.add(new Chunk(payload));
                    state.upToDate.set(false);
                    return;
                }

                if (item instanceof StreamEvent.Control control) {
                    state.recordOffset(control.streamNextOffset());
                    return;
                }

                if (item instanceof StreamEvent.UpToDate upToDate) {
                    state.upToDate.set(true);
                    state.recordOffset(upToDate.nextOffset());
                    if (state.waitForUpToDate || state.chunks.size() >= state.maxChunks) {
                        state.finish();
                    }
                }
            }

            @Override
            public void onError(Throwable throwable) {
                state.error.set(throwable);
                state.finish();
            }

            @Override
            public void onComplete() {
                state.closed = true;
                state.upToDate.set(true);
                state.finish();
            }
        });

        boolean completed = state.done.await(timeoutMs, TimeUnit.MILLISECONDS);
        if (!completed) {
            state.timedOut = true;
            state.finish();
        }

        if (state.error.get() != null) {
            return errorFromException("read", state.error.get());
        }

        boolean upToDate = state.upToDate.get();
        if (!upToDate && state.timedOut && state.chunks.isEmpty()) {
            upToDate = true;
        }

        Map<String, Object> out = successNode("read");
        out.put("status", !sse && state.chunks.isEmpty() ? 204 : 200);
        out.put("streamClosed", state.closed);
        List<Map<String, Object>> chunks = new ArrayList<>();
        for (Chunk chunk : state.chunks) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("data", chunk.data);
            if (chunk.offset != null) {
                c.put("offset", chunk.offset);
            }
            chunks.add(c);
        }
        out.put("chunks", chunks);

        String finalOffset = state.lastOffset.get();
        if (finalOffset == null && offset != null) {
            finalOffset = offset.value();
        }
        if (finalOffset != null) {
            out.put("offset", finalOffset);
        }
        out.put("upToDate", upToDate);
        return out;
    }

    private Map<String, Object> handleHead(Map<String, Object> command) throws Exception {
        String path = require(command, "path");
        URI uri = resolveStreamUri(path);

        HeadResult result = client.head(uri);
        if (result.status() >= 400) {
            return errorForStatus("head", result.status(), command);
        }

        if (result.contentType() != null) {
            contentTypes.put(path, result.contentType());
        }

        Map<String, Object> out = successNode("head");
        out.put("streamClosed", result.streamClosed());
        out.put("status", 200);
        if (result.nextOffset() != null) {
            out.put("offset", result.nextOffset().value());
        }
        if (result.contentType() != null) {
            out.put("contentType", result.contentType());
        }
        if (result.ttlSeconds() != null) {
            out.put("ttlSeconds", result.ttlSeconds());
        }
        if (result.expiresAt() != null) {
            out.put("expiresAt", result.expiresAt().toString());
        }
        return out;
    }

    private Map<String, Object> handleDelete(Map<String, Object> command) throws Exception {
        String path = require(command, "path");
        URI uri = resolveStreamUri(path);

        HeadResult head = client.head(uri);
        if (head.status() >= 400) {
            return errorForStatus("delete", head.status(), command);
        }

        client.delete(uri);
        contentTypes.remove(path);
        producers.keySet().removeIf(key -> key.path().equals(path));

        Map<String, Object> out = successNode("delete");
        out.put("status", 200);
        return out;
    }

    private static String text(Map<String, Object> node, String field) {
        Object value = node == null ? null : node.get(field);
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return s;
        }
        return String.valueOf(value);
    }

    private static String require(Map<String, Object> node, String field) {
        String value = text(node, field);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required field: " + field);
        }
        return value;
    }

    private static Long longValue(Map<String, Object> node, String field) {
        Object value = node == null ? null : node.get(field);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int intValue(Map<String, Object> node, String field, int defaultValue) {
        Object value = node == null ? null : node.get(field);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static boolean booleanValue(Map<String, Object> node, String field) {
        Object value = node == null ? null : node.get(field);
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(value.toString());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Map<String, Object> node, String field) {
        Object value = node == null ? null : node.get(field);
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return null;
    }

    private static Offset parseOffset(String offset) {
        if (offset == null || offset.isBlank()) {
            return Offset.beginning();
        }
        return new Offset(offset);
    }

    private Map<String, String> mergeHeaders(Map<String, Object> headersNode) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (headersNode != null) {
            for (Map.Entry<String, Object> entry : headersNode.entrySet()) {
                if (entry.getValue() != null) {
                    headers.put(entry.getKey(), entry.getValue().toString());
                }
            }
        }
        return headers;
    }

    private URI resolveStreamUri(String path) {
        if (serverUrl == null || serverUrl.isBlank()) {
            throw new IllegalStateException("Adapter not initialized");
        }
        URI base = URI.create(serverUrl);
        return base.resolve(path);
    }

    private String resolveContentTypeFallback(URI uri, String path) {
        try {
            HeadResult head = client.head(uri);
            if (head.status() < 400 && head.contentType() != null) {
                contentTypes.put(path, head.contentType());
                return head.contentType();
            }
        } catch (Exception ignored) {
        }
        return DEFAULT_CONTENT_TYPE;
    }

    private static byte[] decodeBody(Map<String, Object> command) {
        String data = text(command, "data");
        if (data == null) {
            data = "";
        }
        boolean binary = booleanValue(command, "binary");
        if (binary) {
            return Base64.getDecoder().decode(data);
        }
        return data.getBytes(StandardCharsets.UTF_8);
    }

    private static String decodeUtf8(ByteBuffer buffer) {
        ByteBuffer dup = buffer.asReadOnlyBuffer();
        byte[] bytes = new byte[dup.remaining()];
        dup.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static Map<String, Object> successNode(String type) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("type", type);
        node.put("success", true);
        return node;
    }

    private static Map<String, Object> errorForStatus(String commandType, int status, Map<String, Object> command) {
        String code = errorCodeForStatus(commandType, status, command);
        return errorNode(commandType, status, code, "HTTP " + status + " for " + text(command, "path"));
    }

    private static Map<String, Object> errorNode(String commandType, Integer status, String errorCode, String message) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("type", "error");
        node.put("success", false);
        node.put("commandType", commandType);
        if (status != null) {
            node.put("status", status);
        }
        node.put("errorCode", errorCode);
        node.put("message", message);
        return node;
    }

    private static Map<String, Object> errorFromException(String commandType, Throwable error) {
        String code = "INTERNAL_ERROR";
        String message = error.getMessage() == null ? error.toString() : error.getMessage();
        Integer status = null;

        if (error instanceof JsonException || ("read".equals(commandType) && error instanceof IllegalArgumentException)) {
            code = "PARSE_ERROR";
        } else if (isTimeout(error)) {
            code = "TIMEOUT";
        } else if (isNetworkError(error)) {
            code = "NETWORK_ERROR";
        } else {
            Integer extractedStatus = extractHttpStatus(error);
            if (extractedStatus != null) {
                status = extractedStatus;
                code = errorCodeForStatus(commandType, extractedStatus, null);
            }
        }

        return errorNode(commandType, status, code, message);
    }

    private static Integer extractHttpStatus(Throwable error) {
        String msg = error.getMessage();
        if (msg == null) return null;

        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("status=(\\d+)").matcher(msg);
        if (matcher.find()) {
            return Integer.parseInt(matcher.group(1));
        }
        return null;
    }

    private static boolean isTimeout(Throwable error) {
        return error instanceof HttpTimeoutException
                || error instanceof java.net.SocketTimeoutException;
    }

    private static boolean isNetworkError(Throwable error) {
        return error instanceof java.net.ConnectException
                || error instanceof java.net.UnknownHostException;
    }

    private static String errorCodeForStatus(String commandType, int status, Map<String, Object> command) {
        if (status == 404 || status == 410) {
            return "NOT_FOUND";
        }
        if (status == 409) {
            if ("append".equals(commandType) && command != null && command.containsKey("seq")) {
                return "SEQUENCE_CONFLICT";
            }
            return "CONFLICT";
        }
        if (status == 400) {
            if ("read".equals(commandType)) {
                return "INVALID_OFFSET";
            }
            return "UNEXPECTED_STATUS";
        }
        if (status == 501) {
            return "NOT_SUPPORTED";
        }
        if (status == 408 || status == 504) {
            return "TIMEOUT";
        }
        return "UNEXPECTED_STATUS";
    }

    private static int normalizeSuccessStatus(int status) {
        if (status == 204) {
            return 200;
        }
        return status;
    }

    private static <T> T executeWithRetries(CallableWithStatus<T> callable, StatusExtractor<T> statusExtractor,
                                            boolean retryNetworkErrors) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                T result = callable.call();
                if (!shouldRetry(statusExtractor.status(result)) || attempt >= MAX_RETRIES) return result;
            } catch (IOException e) {
                if (!retryNetworkErrors || attempt >= MAX_RETRIES) throw e;
            }
            Thread.sleep(RETRY_DELAY_MS);
        }
    }

    private static boolean shouldRetry(int status) {
        return status == 500 || status == 503 || status == 429;
    }

    @FunctionalInterface
    private interface CallableWithStatus<T> {
        T call() throws Exception;
    }

    @FunctionalInterface
    private interface StatusExtractor<T> {
        int status(T result);
    }

    private static final class Chunk {
        private final String data;
        private String offset;

        private Chunk(String data) {
            this.data = data;
        }
    }

    private static final class LiveReadState {
        private final List<Chunk> chunks = new ArrayList<>();
        private final AtomicReference<String> lastOffset = new AtomicReference<>();
        private final AtomicBoolean upToDate = new AtomicBoolean(false);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile Flow.Subscription subscription;
        private volatile boolean timedOut;
        private volatile boolean closed;

        private final int maxChunks;
        private final boolean waitForUpToDate;

        private LiveReadState(int maxChunks, boolean waitForUpToDate) {
            this.maxChunks = maxChunks;
            this.waitForUpToDate = waitForUpToDate;
        }

        private void finish() {
            if (finished.compareAndSet(false, true)) {
                done.countDown();
                cancel();
            }
        }

        private void cancel() {
            Flow.Subscription sub = subscription;
            if (sub != null) {
                sub.cancel();
            }
        }

        private void recordOffset(Offset offset) {
            lastOffset.set(offset.value());
            if (!chunks.isEmpty()) {
                Chunk last = chunks.get(chunks.size() - 1);
                if (last.offset == null) last.offset = offset.value();
            }
        }
    }
}

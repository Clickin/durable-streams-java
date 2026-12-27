package io.github.clickin.spring.webflux;

import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.HttpMethod;
import io.github.clickin.server.core.ResponseBody;
import io.github.clickin.server.core.SseFrame;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ZeroCopyHttpOutputMessage;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayInputStream;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Spring WebFlux functional handler adapter for Durable Streams.
 *
 * <p>Can be mapped using {@link org.springframework.web.reactive.function.server.RouterFunction}.
 *
 * <p>Example:
 * <pre>{@code
 * @Bean
 * public RouterFunction<ServerResponse> durableStreamsRoutes(DurableStreamsWebFluxAdapter adapter) {
 *     return RouterFunctions.route()
 *         .add(RouterFunctions.route(req -> true, adapter::handle))
 *         .build();
 * }
 * }</pre>
 *
 * <p>Uses {@link reactor.core.scheduler.Schedulers#boundedElastic()} for blocking store operations.
 */
public final class DurableStreamsWebFluxAdapter {
    private static final DefaultDataBufferFactory DATA_BUFFER_FACTORY = new DefaultDataBufferFactory();

    private final DurableStreamsHandler handler;

    public DurableStreamsWebFluxAdapter(DurableStreamsHandler handler) {
        this.handler = handler;
    }

    public Mono<ServerResponse> handle(ServerRequest req) {
        return req.bodyToMono(byte[].class)
                .defaultIfEmpty(new byte[0])
                .flatMap(body -> Mono.fromCallable(() -> handler.handle(toEngineRequest(req, body)))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMap(this::toWebResponse));
    }

    private static io.github.clickin.server.core.ServerRequest toEngineRequest(ServerRequest req, byte[] body) {
        HttpMethod method = HttpMethod.valueOf(req.method().name());
        Map<String, List<String>> headers = new LinkedHashMap<>();
        req.headers().asHttpHeaders().forEach((k, v) -> headers.put(k, List.copyOf(v)));
        ByteArrayInputStream in = (body == null || body.length == 0) ? null : new ByteArrayInputStream(body);
        return new io.github.clickin.server.core.ServerRequest(method, req.uri(), headers, in);
    }

    private Mono<ServerResponse> toWebResponse(io.github.clickin.server.core.ServerResponse response) {
        ServerResponse.BodyBuilder builder = ServerResponse.status(response.status());
        response.headers().forEach((k, v) -> v.forEach(value -> builder.header(k, value)));

        ResponseBody body = response.body();
        if (body instanceof ResponseBody.Empty) {
            return builder.build();
        }
        if (body instanceof ResponseBody.Bytes bytes) {
            return builder.bodyValue(bytes.bytes());
        }
        if (body instanceof ResponseBody.FileRegion region) {
            var file = region.region();
            return builder.contentLength(file.length()).body((out, context) -> {
                if (file.length() == 0) return out.setComplete();
                if (out instanceof ZeroCopyHttpOutputMessage nativeResponse) {
                    return nativeResponse.writeWith(file.path(), file.position(), file.length());
                }
                Flux<DataBuffer> data = DataBufferUtils.readAsynchronousFileChannel(
                        () -> AsynchronousFileChannel.open(file.path()), file.position(), out.bufferFactory(),
                        Math.min(file.length(), 64 * 1024));
                return out.writeWith(DataBufferUtils.takeUntilByteCount(data, file.length())
                        .subscribeOn(Schedulers.boundedElastic()));
            });
        }
        if (body instanceof ResponseBody.Sse sse) {
            Flux<DataBuffer> stream = JdkFlowAdapter.flowPublisherToFlux(sse.publisher())
                    .bufferUntil(frame -> "control".equals(frame.event()))
                    .map(batch -> batch.stream().map(SseFrame::render).collect(Collectors.joining()))
                    .map(text -> DATA_BUFFER_FACTORY.wrap(text.getBytes(StandardCharsets.UTF_8)));

            return builder.headers(headers -> {
                headers.set(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE);
                headers.remove(HttpHeaders.CONTENT_LENGTH);
            }).body((out, context) -> out.writeAndFlushWith(stream.map(Mono::just)));
        }
        return builder.build();
    }
}

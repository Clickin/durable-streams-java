package io.github.clickin.micronaut;

import io.github.clickin.server.core.HttpMethod;
import io.github.clickin.server.core.ResponseBody;
import io.github.clickin.server.core.ServerRequest;
import io.github.clickin.server.core.ServerResponse;
import io.github.clickin.server.core.SseFrame;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.MutableHttpResponse;
import org.reactivestreams.Publisher;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;

/**
 * Micronaut HTTP controller adapter for Durable Streams.
 *
 * <p>Usage:
 * <pre>{@code
 * @Controller("/")
 * public class DurableStreamsController {
 *     private final DurableStreamsHandler handler;
 *
 *     public DurableStreamsController(DurableStreamsHandler handler) {
 *         this.handler = handler;
 *     }
 *
 *     @Get("/{+path}")
 *     public HttpResponse<?> get(HttpRequest<?> request) {
 *         return DurableStreamsMicronautAdapter.handle(request, handler);
 *     }
 *
 *     // ... map other methods (POST, PUT, DELETE, HEAD) similarly
 * }
 * }</pre>
 */
public final class DurableStreamsMicronautAdapter {
    private DurableStreamsMicronautAdapter() {
    }

    public static HttpResponse<?> handle(HttpRequest<?> request, DurableStreamsHandler handler) {
        ServerResponse response = handler.handle(toEngineRequest(request));
        MutableHttpResponse<?> out = HttpResponse.status(HttpStatus.valueOf(response.status()));
        response.headers().forEach((k, v) -> v.forEach(value -> out.header(k, value)));

        ResponseBody body = response.body();
        if (body instanceof ResponseBody.Empty) {
            return out;
        }
        if (body instanceof ResponseBody.Bytes bytes) {
            return out.body(bytes.bytes());
        }
        if (body instanceof ResponseBody.FileRegion region) {
            return out.body(region.region().openStream());
        }
        if (body instanceof ResponseBody.Sse sse) {
            Publisher<String> stream = toTextPublisher(sse.publisher());
            return out.contentType(MediaType.TEXT_EVENT_STREAM_TYPE).body(stream);
        }
        return out;
    }

    private static URI toAbsoluteUri(HttpRequest<?> request) {
        URI uri = request.getUri();
        if (uri.getScheme() != null && uri.getAuthority() != null) {
            return uri;
        }

        String host = request.getHeaders().get("Host");
        if (host == null || host.isBlank()) {
            host = request.getHeaders().get("host");
        }
        if (host == null || host.isBlank()) {
            host = request.getServerName();
        }
        if (host == null || host.isBlank()) {
            host = "localhost";
        }

        String scheme = request.isSecure() ? "https" : "http";
        String rawPath = uri.getRawPath();
        if (rawPath == null) {
            rawPath = uri.getPath();
        }
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = "/";
        }
        String rawQuery = uri.getRawQuery();

        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(host);
        if (rawPath.charAt(0) != '/') {
            sb.append('/');
        }
        sb.append(rawPath);
        if (rawQuery != null && !rawQuery.isEmpty()) {
            sb.append('?').append(rawQuery);
        }
        return URI.create(sb.toString());
    }

    private static ServerRequest toEngineRequest(HttpRequest<?> request) {
        io.micronaut.http.HttpMethod requestMethod = request.getMethod();
        HttpMethod method = switch (requestMethod) {
            case GET -> HttpMethod.GET;
            case HEAD -> HttpMethod.HEAD;
            case PUT -> HttpMethod.PUT;
            case POST -> HttpMethod.POST;
            case DELETE -> HttpMethod.DELETE;
            default -> throw new IllegalArgumentException("unsupported method: " + requestMethod);
        };
        URI uri = toAbsoluteUri(request);

        Map<String, List<String>> headers = new LinkedHashMap<>();
        request.getHeaders().names().forEach(name -> headers.put(name, request.getHeaders().getAll(name)));

        byte[] bytes = toBytes(request.getBody().orElse(null));
        ByteArrayInputStream body = (bytes == null || bytes.length == 0) ? null : new ByteArrayInputStream(bytes);
        return new ServerRequest(method, uri, headers, body);
    }

    private static byte[] toBytes(Object body) {
        if (body == null) {
            return null;
        }
        if (body instanceof byte[] bytes) {
            return bytes;
        }
        if (body instanceof CharSequence text) {
            return text.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (body instanceof ByteBuffer buffer) {
            ByteBuffer copy = buffer.slice();
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            return bytes;
        }
        return null;
    }

    private static Publisher<String> toTextPublisher(Flow.Publisher<SseFrame> publisher) {
        return subscriber -> publisher.subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription upstream;
            private String pendingData = "";

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                upstream = subscription;
                subscriber.onSubscribe(new org.reactivestreams.Subscription() {
                    @Override
                    public void request(long n) {
                        subscription.request(n);
                    }

                    @Override
                    public void cancel() {
                        subscription.cancel();
                    }
                });
            }

            @Override
            public void onNext(SseFrame item) {
                if ("data".equals(item.event())) {
                    pendingData = item.render();
                    // One downstream item includes the following control frame.
                    upstream.request(1);
                    return;
                }
                String batch = pendingData + item.render();
                pendingData = "";
                subscriber.onNext(batch);
            }

            @Override
            public void onError(Throwable throwable) {
                subscriber.onError(throwable);
            }

            @Override
            public void onComplete() {
                subscriber.onComplete();
            }
        });
    }
}

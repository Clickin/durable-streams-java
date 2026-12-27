package io.github.clickin.servlet;

import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.HttpMethod;
import io.github.clickin.server.core.ResponseBody;
import io.github.clickin.server.core.ServerRequest;
import io.github.clickin.server.core.ServerResponse;
import io.github.clickin.server.core.SseFrame;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;

/**
 * Servlet adapter for Durable Streams.
 *
 * <p>Can be registered as a standard {@link HttpServlet} in any Servlet container (Tomcat, Jetty, Undertow, etc.)
 * or used within Spring MVC via {@code ServletRegistrationBean}.
 *
 * <p>Usage:
 * <pre>{@code
 * @Bean
 * public ServletRegistrationBean<DurableStreamsServlet> durableStreamsServlet(DurableStreamsHandler handler) {
 *     return new ServletRegistrationBean<>(new DurableStreamsServlet(handler), "/streams/*");
 * }
 * }</pre>
 *
 * <p>Supports Async Context for efficient SSE and Long-Polling.
 */
public final class DurableStreamsServlet extends HttpServlet {
    private final DurableStreamsHandler handler;

    /**
     * Creates a new servlet adapter.
     *
     * @param handler the protocol handler
     */
    public DurableStreamsServlet(DurableStreamsHandler handler) {
        this.handler = handler;
    }


    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        try {
            ServerRequest engineReq = toEngineRequest(req);
            ServerResponse engineResp = handler.handle(engineReq);

            resp.setStatus(engineResp.status());
            engineResp.headers().forEach((k, vals) -> vals.forEach(v -> resp.addHeader(k, v)));

            ResponseBody body = engineResp.body();
            if (body instanceof ResponseBody.Empty) {
                return;
            }
            if (body instanceof ResponseBody.Bytes bytes) {
                resp.getOutputStream().write(bytes.bytes());
                return;
            }
            if (body instanceof ResponseBody.FileRegion region) {
                var file = region.region();
                resp.setContentLengthLong(file.length());
                if (Boolean.TRUE.equals(req.getAttribute("org.apache.tomcat.sendfile.support"))
                        && !(resp instanceof jakarta.servlet.http.HttpServletResponseWrapper)) {
                    req.setAttribute("org.apache.tomcat.sendfile.filename", file.path().toRealPath().toString());
                    req.setAttribute("org.apache.tomcat.sendfile.start", file.position());
                    req.setAttribute("org.apache.tomcat.sendfile.end", file.position() + file.length());
                } else {
                    file.writeTo(resp.getOutputStream());
                }
                return;
            }
            if (body instanceof ResponseBody.Sse sse) {
                resp.setContentType("text/event-stream");

                AsyncContext async = req.startAsync();
                async.setTimeout(0);

                java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean(false);

                Flow.Publisher<SseFrame> pub = sse.publisher();
                pub.subscribe(new Flow.Subscriber<>() {
                    private Flow.Subscription subscription;

                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        this.subscription = subscription;
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(SseFrame item) {
                        try {
                            resp.getOutputStream().write(item.render().getBytes(StandardCharsets.UTF_8));
                            if ("control".equals(item.event())) resp.getOutputStream().flush();
                        } catch (IOException e) {
                            subscription.cancel();
                            if (completed.compareAndSet(false, true)) {
                                async.complete();
                            }
                        }
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        if (completed.compareAndSet(false, true)) {
                            async.complete();
                        }
                    }

                    @Override
                    public void onComplete() {
                        if (completed.compareAndSet(false, true)) {
                            async.complete();
                        }
                    }
                });
            }
        } catch (Exception e) {
            resp.setStatus(500);
        }
    }

    private static ServerRequest toEngineRequest(HttpServletRequest req) throws Exception {
        HttpMethod method = HttpMethod.valueOf(req.getMethod());
        URI uri = new URI(req.getRequestURL().toString() + (req.getQueryString() == null ? "" : "?" + req.getQueryString()));

        Map<String, List<String>> headers = new LinkedHashMap<>();
        Enumeration<String> names = req.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            headers.put(name, Collections.list(req.getHeaders(name)));
        }

        InputStream body = method == HttpMethod.POST || method == HttpMethod.PUT ? requestBody(req) : null;
        return new ServerRequest(method, uri, headers, body);
    }

    private static InputStream requestBody(HttpServletRequest req) throws IOException {
        long length = req.getContentLengthLong();
        if (length == 0) return null;
        if (length > 0) return req.getInputStream();
        // Chunked requests may have no body, which is distinct from an empty append.
        PushbackInputStream in = new PushbackInputStream(req.getInputStream());
        int first = in.read();
        if (first < 0) return null;
        in.unread(first);
        return in;
    }
}

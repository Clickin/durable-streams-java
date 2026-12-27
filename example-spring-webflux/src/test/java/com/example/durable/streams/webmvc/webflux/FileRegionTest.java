package com.example.durable.streams.webmvc.webflux;

import io.github.clickin.server.core.BlockingFileStreamStore;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.metadata.InMemoryMetadataStore;
import io.github.clickin.server.spi.StreamConfig;
import io.github.clickin.spring.webflux.DurableStreamsWebFluxAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ZeroCopyHttpOutputMessage;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.RouterFunctions;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FileRegionTest {
    @Test
    void usesNativeRangeWhenSupportedAndLimitsFallback(@TempDir Path dir) throws Exception {
        try (var store = new BlockingFileStreamStore(dir, new InMemoryMetadataStore())) {
            URI url = URI.create("http://localhost/stream");
            var start = store.create(url, new StreamConfig("text/plain", null, null),
                    new ByteArrayInputStream("ab".getBytes())).nextOffset();
            store.append(url, "text/plain", null, new ByteArrayInputStream("cdef".getBytes()));
            var adapter = new DurableStreamsWebFluxAdapter(DurableStreamsHandler.builder(store).maxChunkSize(2).build());
            var handler = RouterFunctions.toWebHandler(RouterFunctions.route(req -> true, adapter::handle));
            var request = MockServerHttpRequest.get(url + "?offset=" + start.value()).build();

            class NativeResponse extends MockServerHttpResponse implements ZeroCopyHttpOutputMessage {
                Path path;

                @Override
                public Mono<Void> writeWith(Path file, long position, long count) {
                    path = file;
                    assertEquals(2, position);
                    assertEquals(2, count);
                    return setComplete();
                }
            }
            var nativeResponse = new NativeResponse();
            handler.handle(MockServerWebExchange.from(request).mutate().response(nativeResponse).build()).block();
            assertTrue(Files.isRegularFile(nativeResponse.path));
            assertEquals(2, nativeResponse.getHeaders().getContentLength());

            var fallback = MockServerWebExchange.from(request);
            handler.handle(fallback).block();
            assertEquals("cd", fallback.getResponse().getBodyAsString().block());
        }
    }
}

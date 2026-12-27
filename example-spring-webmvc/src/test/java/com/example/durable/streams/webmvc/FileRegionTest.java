package com.example.durable.streams.webmvc;

import io.github.clickin.server.core.BlockingFileStreamStore;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.metadata.InMemoryMetadataStore;
import io.github.clickin.server.spi.StreamConfig;
import io.github.clickin.servlet.DurableStreamsServlet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FileRegionTest {
    @Test
    void requestsTomcatSendfileOnlyWhenSupported(@TempDir Path dir) throws Exception {
        try (var store = new BlockingFileStreamStore(dir, new InMemoryMetadataStore())) {
            URI url = URI.create("http://localhost/stream");
            var start = store.create(url, new StreamConfig("text/plain", null, null),
                    new ByteArrayInputStream("ab".getBytes())).nextOffset();
            store.append(url, "text/plain", null, new ByteArrayInputStream("cdef".getBytes()));
            var servlet = new DurableStreamsServlet(DurableStreamsHandler.builder(store).maxChunkSize(2).build());
            var request = new MockHttpServletRequest("GET", "/stream");
            request.setQueryString("offset=" + start.value());
            var fallback = new MockHttpServletResponse();
            servlet.service(request, fallback);
            assertEquals("cd", fallback.getContentAsString());

            request.setAttribute("org.apache.tomcat.sendfile.support", true);
            var response = new MockHttpServletResponse();
            servlet.service(request, response);
            assertEquals(2, response.getContentLengthLong());
            assertEquals(0, response.getContentAsByteArray().length);
            assertEquals(2L, request.getAttribute("org.apache.tomcat.sendfile.start"));
            assertEquals(4L, request.getAttribute("org.apache.tomcat.sendfile.end"));
            assertTrue(Files.isRegularFile(Path.of((String) request.getAttribute("org.apache.tomcat.sendfile.filename"))));
        }
    }
}

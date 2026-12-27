package io.github.clickin.server.spi;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FileRegionTest {
    @Test
    void neverReadsPastTheRegionOrSilentlyTruncates(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("data"), "abcdef");
        var region = new ReadOutcome.FileRegion(file, 2, 2);
        try (var in = region.openStream()) {
            assertEquals('c', in.read());
            assertArrayEquals(new byte[]{'d'}, in.readAllBytes());
            assertEquals(-1, in.read());
        }
        Files.writeString(file, "abc");
        assertThrows(EOFException.class, () -> region.writeTo(new ByteArrayOutputStream()));
        try (var in = region.openStream()) {
            assertThrows(EOFException.class, in::readAllBytes);
        }
    }
}

package io.github.clickin.server.spi;

import io.github.clickin.core.Offset;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.Objects;
import java.util.Optional;

/**
 * Result of a read (GET) operation in catch-up or live modes.
 */
public final class ReadOutcome {

    public enum Status {
        /** Content returned (200) or 304 if up-to-date. */
        OK,
        /** Stream not found (404). */
        NOT_FOUND,
        /** Stream expired or deleted (410). */
        GONE,
        /** Invalid request parameters (400). */
        BAD_REQUEST
    }

    private final Status status;
    private final byte[] body;
    private final String contentType;
    private final Offset nextOffset;
    private final boolean upToDate;
    private final String etag;
    private final Optional<String> streamCursor;
    private final FileRegion fileRegion;
    private final boolean closed;

    /**
     * Creates a new read outcome with in-memory body.
     *
     * @param status the status
     * @param body the body bytes (may be null for 304 or empty)
     * @param contentType the content type
     * @param nextOffset the next offset
     * @param upToDate true if reader is up-to-date
     * @param etag the ETag
     * @param streamCursor the optional cursor for live mode
     */
    public ReadOutcome(
            Status status,
            byte[] body,
            String contentType,
            Offset nextOffset,
            boolean upToDate,
            String etag,
            String streamCursor
    ) {
        this(status, body, contentType, nextOffset, upToDate, etag, streamCursor, null);
    }

    /**
     * Creates a new read outcome with optional zero-copy file region.
     *
     * @param status the status
     * @param body the body bytes (may be null)
     * @param contentType the content type
     * @param nextOffset the next offset
     * @param upToDate true if reader is up-to-date
     * @param etag the ETag
     * @param streamCursor the optional cursor
     * @param fileRegion the optional file region for zero-copy transfer
     */
    public ReadOutcome(
            Status status,
            byte[] body,
            String contentType,
            Offset nextOffset,
            boolean upToDate,
            String etag,
            String streamCursor,
            FileRegion fileRegion
    ) {
        this(status, body, contentType, nextOffset, upToDate, etag, streamCursor, fileRegion, false);
    }

    public ReadOutcome(Status status, byte[] body, String contentType, Offset nextOffset, boolean upToDate,
                       String etag, String streamCursor, boolean closed) {
        this(status, body, contentType, nextOffset, upToDate, etag, streamCursor, null, closed);
    }

    public ReadOutcome(Status status, byte[] body, String contentType, Offset nextOffset, boolean upToDate,
                       String etag, String streamCursor, FileRegion fileRegion, boolean closed) {
        this.closed = closed;
        this.status = Objects.requireNonNull(status, "status");
        this.body = body;
        this.contentType = contentType;
        this.nextOffset = nextOffset;
        this.upToDate = upToDate;
        this.etag = etag;
        this.streamCursor = Optional.ofNullable(streamCursor);
        this.fileRegion = fileRegion;
    }



    public Status status() {
        return status;
    }

    public byte[] body() {
        return body;
    }

    public String contentType() {
        return contentType;
    }

    public Offset nextOffset() {
        return nextOffset;
    }

    public boolean upToDate() {
        return upToDate;
    }

    /** Closure as of this read. Only signal EOF to the reader when also up to date. */
    public boolean closed() {
        return closed;
    }

    public String etag() {
        return etag;
    }

    public Optional<String> streamCursor() {
        return streamCursor;
    }

    public Optional<FileRegion> fileRegion() {
        return Optional.ofNullable(fileRegion);
    }

    public record FileRegion(java.nio.file.Path path, long position, int length) {
        public FileRegion {
            Objects.requireNonNull(path, "path");
            if (position < 0) throw new IllegalArgumentException("position must be non-negative");
            if (length < 0 || position > Long.MAX_VALUE - length) throw new IllegalArgumentException("invalid region length");
        }

        /** Blocking fallback for transports without a native file-region API. Does not close the output. */
        public void writeTo(OutputStream output) throws IOException {
            try (FileChannel file = FileChannel.open(path)) {
                var target = Channels.newChannel(output);
                long end = position + length;
                for (long offset = position; offset < end; ) {
                    long written = file.transferTo(offset, end - offset, target);
                    if (written == 0) throw new EOFException("Incomplete file region");
                    offset += written;
                }
            }
        }

        /** For adapters that require an InputStream. The consumer owns the returned stream. */
        public InputStream openStream() {
            try {
                InputStream file = Files.newInputStream(path);
                try {
                    file.skipNBytes(position);
                } catch (IOException failure) {
                    file.close();
                    throw failure;
                }
                return new InputStream() {
                    private int remaining = length;

                    @Override
                    public int read() throws IOException {
                        if (remaining == 0) return -1;
                        int value = file.read();
                        if (value < 0) throw new EOFException("Incomplete file region");
                        remaining--;
                        return value;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        Objects.checkFromIndexSize(off, len, b.length);
                        if (len == 0) return 0;
                        if (remaining == 0) return -1;
                        int n = file.read(b, off, Math.min(len, remaining));
                        if (n < 0) throw new EOFException("Incomplete file region");
                        remaining -= n;
                        return n;
                    }

                    @Override
                    public void close() throws IOException {
                        file.close();
                    }
                };
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

}

package io.github.clickin.server.spi;

import java.time.Instant;
import java.util.Optional;

/**
 * Wrapper around core StreamConfig for SPI usage.
 *
 * <p>Provides accessors for content type, TTL, and expiration.
 */
public final class StreamConfig {
    private final io.github.clickin.core.StreamConfig delegate;
    private final boolean closed;

    /**
     * Creates a new stream configuration.
     *
     * @param contentType the MIME type
     * @param ttlSeconds the TTL in seconds (optional)
     * @param expiresAt the absolute expiration (optional)
     */
    public StreamConfig(String contentType, Long ttlSeconds, Instant expiresAt) {
        this(contentType, ttlSeconds, expiresAt, false);
    }

    public StreamConfig(String contentType, Long ttlSeconds, Instant expiresAt, boolean closed) {
        this.closed = closed;
        this.delegate = new io.github.clickin.core.StreamConfig(contentType, ttlSeconds, expiresAt);
    }


    public io.github.clickin.core.StreamConfig unwrap() {
        return delegate;
    }

    /** Whether the stream should be created closed. */
    public boolean closed() {
        return closed;
    }

    public String contentType() {
        return delegate.contentType();
    }

    public Optional<Long> ttlSeconds() {
        return Optional.ofNullable(delegate.ttlSeconds());
    }

    public Optional<Instant> expiresAt() {
        return Optional.ofNullable(delegate.expiresAt());
    }
}

package io.github.clickin.client;

import io.github.clickin.core.Offset;

import java.time.Instant;

/**
 * Result of a HEAD operation (metadata retrieval).
 *
 * @param status the HTTP status code
 * @param contentType the Content-Type of the stream
 * @param nextOffset the current next offset (end) of the stream
 * @param ttlSeconds the stream's TTL in seconds (optional)
 * @param expiresAt the stream's absolute expiration time (optional)
 * @param streamClosed whether this response indicates the stream is closed
 */
public record HeadResult(int status, String contentType, Offset nextOffset, Long ttlSeconds, Instant expiresAt,
                         boolean streamClosed) {
    public HeadResult(int status, String contentType, Offset nextOffset, Long ttlSeconds, Instant expiresAt) {
        this(status, contentType, nextOffset, ttlSeconds, expiresAt, false);
    }
}

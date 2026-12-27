package io.github.clickin.server.core.metadata;

import io.github.clickin.core.Offset;
import io.github.clickin.server.spi.StreamConfig;

import java.time.Instant;
import java.util.Objects;

public record FileStreamMetadata(
        String streamId,
        StreamConfig config,
        Offset nextOffset,
        Instant expiresAt,
        String lastSeq,
        boolean closed
) {
    public FileStreamMetadata {
        Objects.requireNonNull(streamId, "streamId");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(nextOffset, "nextOffset");
    }

    public FileStreamMetadata(String streamId, StreamConfig config, Offset nextOffset, Instant expiresAt) {
        this(streamId, config, nextOffset, expiresAt, null);
    }

    public FileStreamMetadata(String streamId, StreamConfig config, Offset nextOffset, Instant expiresAt, String lastSeq) {
        this(streamId, config, nextOffset, expiresAt, lastSeq, config.closed());
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && !expiresAt.isAfter(now);
    }

    public FileStreamMetadata withNextOffset(Offset newOffset) {
        return new FileStreamMetadata(streamId, config, newOffset, expiresAt, lastSeq, closed);
    }

    public FileStreamMetadata withNextOffsetAndSeq(Offset newOffset, String newSeq) {
        return new FileStreamMetadata(streamId, config, newOffset, expiresAt, newSeq, closed);
    }
}

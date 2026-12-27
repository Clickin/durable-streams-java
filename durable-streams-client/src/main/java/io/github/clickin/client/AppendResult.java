package io.github.clickin.client;

import io.github.clickin.core.Offset;

/**
 * Result of an append operation.
 *
 * @param status the HTTP status code (200 if successful)
 * @param nextOffset the offset of the next chunk in the stream
 * @param streamClosed whether this response indicates the stream is closed
 * @param producerEpoch server's current producer epoch, if present
 * @param producerSeq server's highest accepted producer sequence, if present
 */
public record AppendResult(int status, Offset nextOffset,
                           boolean streamClosed, Long producerEpoch, Long producerSeq) {
    public AppendResult(int status, Offset nextOffset) {
        this(status, nextOffset, false, null, null);
    }
}

package io.github.clickin.client;

import io.github.clickin.core.Offset;

/**
 * Result of a read operation.
 *
 * @param status the HTTP status code (e.g. 200, 304, 404)
 * @param body the response body bytes
 * @param contentType the Content-Type header of the response
 * @param nextOffset the value of the Stream-Next-Offset header
 * @param upToDate true if the server reported up-to-date or the closed tail
 * @param etag the ETag of the response
 * @param streamClosed whether this response indicates the stream is closed
 */
public record ReadResult(int status, byte[] body, String contentType, Offset nextOffset, boolean upToDate, String etag,
                         boolean streamClosed) {
    public ReadResult(int status, byte[] body, String contentType, Offset nextOffset, boolean upToDate, String etag) {
        this(status, body, contentType, nextOffset, upToDate, etag, false);
    }
}

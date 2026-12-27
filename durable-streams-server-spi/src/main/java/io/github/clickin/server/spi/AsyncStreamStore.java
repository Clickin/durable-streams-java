package io.github.clickin.server.spi;

import io.github.clickin.core.Offset;

import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Asynchronous storage abstraction for Durable Streams.
 *
 * <p>This is the async counterpart to {@link StreamStore}. All operations return
 * {@link CompletableFuture} and complete asynchronously without blocking the calling thread.
 *
 * <p>Writes can consume the supplied buffer without copying. Do not modify or reuse its
 * backing storage until the write finishes. Cancelling a future does not stop an in-flight write.
 *
 * <p>Implementations may use virtual threads with blocking I/O, or true async I/O.
 * On common platforms {@link java.nio.channels.AsynchronousFileChannel} uses a thread pool,
 * so virtual threads are the recommended approach for scalable blocking I/O.
 *
 * <p>For adapting a blocking {@link StreamStore} to this interface, use
 * {@link BlockingToAsyncAdapter} which runs blocking operations on a provided executor.

 *
 * @see StreamStore
 * @see BlockingToAsyncAdapter
 */
public interface AsyncStreamStore {

    /**
     * Create stream if absent.
     *
     * @param url stream URL
     * @param config requested configuration
     * @param initialBody optional initial content (may be null or empty)
     * @return future completing with create outcome
     */
    CompletableFuture<CreateOutcome> create(URI url, StreamConfig config, ByteBuffer initialBody);

    /**
     * Append to an existing stream.
     *
     * @param url stream URL
     * @param contentType request Content-Type (must match stream's content type)
     * @param streamSeq optional monotonic sequence token (may be null)
     * @param body request body (must not be empty)
     * @return future completing with append outcome
     */
    CompletableFuture<AppendOutcome> append(URI url, String contentType, String streamSeq, ByteBuffer body);

    /** Asynchronous counterpart of the atomic append/close operation in {@link StreamStore}. */
    default CompletableFuture<AppendOutcome> append(URI url, String contentType, String streamSeq, ByteBuffer body, boolean close) {
        if (!close) return append(url, contentType, streamSeq, body);
        return CompletableFuture.completedFuture(new AppendOutcome(AppendOutcome.Status.NOT_SUPPORTED, null, "stream closure not supported"));
    }

    /**
     * Delete a stream.
     *
     * @param url stream URL
     * @return future completing with true if deleted, false if not found
     */
    CompletableFuture<Boolean> delete(URI url);

    /**
     * HEAD metadata.
     *
     * @param url stream URL
     * @return future completing with stream metadata if found
     */
    CompletableFuture<Optional<StreamMetadata>> head(URI url);

    /**
     * Catch-up read (non-live).
     *
     * @param url stream URL
     * @param startOffset position to start reading from
     * @param maxBytesOrMessages maximum bytes (byte streams) or messages (JSON) to return
     * @return future completing with read outcome
     */
    CompletableFuture<ReadOutcome> read(URI url, Offset startOffset, int maxBytesOrMessages);

    /**
     * Await new data becoming available at or beyond the given offset.
     *
     * <p>Unlike the blocking {@link StreamStore#await}, this method returns immediately
     * and the returned future completes when:
     * <ul>
     *   <li>Data becomes available or stream closes (completes with {@code true})</li>
     *   <li>Timeout expires (completes with {@code false})</li>
     *   <li>Stream is deleted or not found (completes with {@code false})</li>
     * </ul>
     *
     * <p>No thread is blocked during the wait period.
     *
     * @param url stream URL
     * @param startOffset position to wait for data at
     * @param timeout maximum time to wait
     * @return future completing with true if data available or stream closed, false if timeout
     */
    CompletableFuture<Boolean> await(URI url, Offset startOffset, Duration timeout);
}

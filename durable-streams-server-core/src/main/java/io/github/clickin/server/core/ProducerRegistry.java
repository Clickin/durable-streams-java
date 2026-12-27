package io.github.clickin.server.core;

import io.github.clickin.core.Headers;
import io.github.clickin.core.Protocol;
import io.github.clickin.server.spi.StreamMetadata;
import io.github.clickin.server.spi.StreamStore;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory producer positions, scoped to a particular incarnation of each stream. */
final class ProducerRegistry {
    private static final String ID = "Producer-Id";
    private static final String EPOCH = "Producer-Epoch";
    private static final String SEQ = "Producer-Seq";

    private final Map<URI, Stream> streams = new ConcurrentHashMap<>();

    ServerResponse append(StreamStore store, URI url, Producer producer, boolean close,
                          Callable<ServerResponse> append) throws Exception {
        return serialized(url, stream -> {
            if (producer == null) return append.call();

            StreamMetadata metadata = store.head(url).orElse(null);
            if (metadata == null) {
                stream.clear();
                return response(404);
            }
            ServerResponse early = stream.check(metadata, producer);
            if (early != null) return early;

            // Commit only after the store has accepted the body and Stream-Seq.
            ServerResponse result = append.call();
            if (result.status() != 200 && result.status() != 204) return result;
            stream.positions.put(producer.id, producer);
            if (close) stream.closedBy = producer;
            return producer.acknowledge(result);
        });
    }

    boolean delete(URI url, Callable<Boolean> delete) throws Exception {
        return serialized(url, stream -> {
            boolean deleted = delete.call();
            stream.clear();
            return deleted;
        });
    }

    @FunctionalInterface
    private interface Write<T> {
        T run(Stream stream) throws Exception;
    }

    private <T> T serialized(URI url, Write<T> write) throws Exception {
        while (true) {
            Stream stream = streams.computeIfAbsent(url, ignored -> new Stream());
            synchronized (stream) {
                // A delete or failed first write may have detached this lock while we waited.
                if (streams.get(url) != stream) continue;
                try {
                    return write.run(stream);
                } finally {
                    if (stream.positions.isEmpty()) streams.remove(url, stream);
                }
            }
        }
    }

    private static final class Stream {
        private final Map<String, Producer> positions = new HashMap<>();
        private String streamId;
        private Producer closedBy;

        void clear() {
            positions.clear();
            closedBy = null;
        }

        ServerResponse check(StreamMetadata metadata, Producer producer) {
            if (!metadata.internalStreamId().equals(streamId)) {
                clear();
                streamId = metadata.internalStreamId();
            }
            Producer last = positions.get(producer.id);
            if (last != null && producer.epoch < last.epoch) return response(403).header(EPOCH, Long.toString(last.epoch));
            if (metadata.closed()) {
                boolean duplicate = producer.equals(closedBy);
                ServerResponse result = response(duplicate ? 204 : 409)
                        .header(Protocol.H_STREAM_CLOSED, Protocol.BOOL_TRUE)
                        .header(Protocol.H_STREAM_NEXT_OFFSET, metadata.nextOffset().value());
                return duplicate ? producer.acknowledge(result) : result;
            }

            if (last == null) return producer.seq == 0 ? null : producer.gap(0);
            if (producer.epoch > last.epoch) return producer.seq == 0 ? null : response(400);
            if (producer.seq <= last.seq) {
                return last.acknowledge(response(204).header(Protocol.H_STREAM_NEXT_OFFSET, metadata.nextOffset().value()));
            }
            return producer.seq == last.seq + 1 ? null : producer.gap(last.seq + 1);
        }
    }

    record Producer(String id, long epoch, long seq) {
        static Producer parse(ServerRequest request) {
            String id = Headers.firstValue(request.headers(), ID).orElse(null);
            String epoch = Headers.firstValue(request.headers(), EPOCH).orElse(null);
            String seq = Headers.firstValue(request.headers(), SEQ).orElse(null);
            if (id == null && epoch == null && seq == null) return null;
            if (id == null || id.isBlank() || epoch == null || seq == null) {
                throw new IllegalArgumentException("Producer-Id, Producer-Epoch and Producer-Seq required together");
            }
            return new Producer(id, number(epoch), number(seq));
        }

        private static long number(String value) {
            for (int i = 0; i < value.length(); i++) {
                char digit = value.charAt(i);
                if (digit < '0' || digit > '9') throw new IllegalArgumentException("invalid producer number");
            }
            return Long.parseLong(value);
        }

        ServerResponse acknowledge(ServerResponse result) {
            return result.header(EPOCH, Long.toString(epoch)).header(SEQ, Long.toString(seq));
        }

        ServerResponse gap(long expected) {
            return response(409).header("Producer-Expected-Seq", Long.toString(expected))
                    .header("Producer-Received-Seq", Long.toString(seq));
        }
    }

    private static ServerResponse response(int status) {
        return new ServerResponse(status, new ResponseBody.Empty()).header("Cache-Control", "no-store");
    }
}

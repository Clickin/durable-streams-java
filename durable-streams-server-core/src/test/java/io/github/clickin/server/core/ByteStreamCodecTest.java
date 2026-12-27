package io.github.clickin.server.core;

import io.github.clickin.server.spi.StreamCodec;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ByteStreamCodecTest {
    private final ByteStreamCodec codec = ByteStreamCodec.INSTANCE;
    private final StreamCodec.State state = codec.createEmpty();

    @Test
    void readsSnapshotsAcrossSegmentsAndAppendsWithoutMaterializingTheInput() throws Exception {
        byte[] data = new byte[64 * 1024 + 13];
        new Random(42).nextBytes(data);
        codec.applyInitial(state, new ShortReads(data, 0, 253));
        codec.append(state, new ShortReads(data, 253, data.length - 253));
        assertThat(codec.size(state)).isEqualTo(data.length);

        var chunk = codec.read(state, 250, 32 * 1024);
        int end = 250 + 32 * 1024;
        assertThat(chunk.body()).isEqualTo(Arrays.copyOfRange(data, 250, end));
        assertThat(chunk.nextPosition()).isEqualTo(end);
        assertThat(chunk.upToDate()).isFalse();
        chunk.body()[0]++;
        assertThat(codec.read(state, 250, 1).body()).containsExactly(data[250]);

        var tail = codec.read(state, end, Integer.MAX_VALUE);
        assertThat(tail.body()).isEqualTo(Arrays.copyOfRange(data, end, data.length));
        assertThat(tail.nextPosition()).isEqualTo(data.length);
        assertThat(tail.upToDate()).isTrue();
    }

    @Test
    void continuesAppendingAtExactSegmentBoundaries() throws Exception {
        byte[] data = new byte[256 + 2 * 8192];
        new Random(17).nextBytes(data);
        for (int start = 0; start < data.length; start += 256) {
            codec.append(state, new ByteArrayInputStream(data, start, 256));
        }
        assertThat(codec.read(state, 0, data.length).body()).isEqualTo(data);
        assertThat(codec.read(state, 256 + 8192, 8192).body())
                .isEqualTo(Arrays.copyOfRange(data, 256 + 8192, data.length));
    }

    @Test
    void failedAppendLeavesTheTailAndNextAppendIntact() throws Exception {
        codec.append(state, new ByteArrayInputStream(new byte[]{1, 2}));
        InputStream failing = new InputStream() {
            int remaining = 32 * 1024;

            @Override
            public int read() throws IOException {
                if (remaining-- <= 0) throw new IOException("interrupted body");
                return 9;
            }
        };
        assertThatThrownBy(() -> codec.append(state, failing)).isInstanceOf(IOException.class);
        assertThat(codec.size(state)).isEqualTo(2);
        assertThat(codec.read(state, 0, 10).body()).containsExactly(1, 2);
        codec.append(state, new ByteArrayInputStream(new byte[]{3, 4}));
        assertThat(codec.read(state, 0, 10).body()).containsExactly(1, 2, 3, 4);
    }

    @Test
    void allowsEmptyInitialBodiesButRejectsEmptyAppendsAndClampsReadBounds() throws Exception {
        codec.applyInitial(state, null);
        codec.applyInitial(state, InputStream.nullInputStream());
        assertThat(codec.size(state)).isZero();
        assertThatThrownBy(() -> codec.append(state, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.append(state, InputStream.nullInputStream()))
                .isInstanceOf(IllegalArgumentException.class);
        codec.append(state, new ByteArrayInputStream(new byte[]{1, 2}));
        assertThat(codec.read(state, -1, 1).body()).containsExactly(1);
        var empty = codec.read(state, 1, -1);
        assertThat(empty.body()).isEmpty();
        assertThat(empty.nextPosition()).isEqualTo(1);
        assertThat(empty.upToDate()).isFalse();
        var beyond = codec.read(state, Long.MAX_VALUE, 1);
        assertThat(beyond.body()).isEmpty();
        assertThat(beyond.nextPosition()).isEqualTo(2);
        assertThat(beyond.upToDate()).isTrue();
    }

    private static final class ShortReads extends ByteArrayInputStream {
        ShortReads(byte[] data, int offset, int length) {
            super(data, offset, length);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            return super.read(buffer, offset, Math.min(17, length));
        }

        @Override
        public byte[] readAllBytes() {
            throw new AssertionError("must stream the input");
        }
    }
}

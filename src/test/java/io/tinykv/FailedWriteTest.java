package io.tinykv;

import io.tinykv.Record.Key;
import io.tinykv.Record.LogRecord;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a full disk or a failed fsync does to the records around it. */
class FailedWriteTest {

    private Path dir;
    private FaultyChannel channel;
    private Segment segment;

    @BeforeEach
    void setUp(@TempDir Path dir) throws IOException {
        this.dir = dir;
        Path file = dir.resolve(Segment.fileNameFor(1));
        channel = new FaultyChannel(FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE));
        segment = new Segment(1, file, channel, 0, false);
    }

    @Test
    @DisplayName("A write that fails halfway doesn't damage the records after it")
    void failedWrite() throws IOException {
        segment.append(record("before"));
        channel.failWrite = true;
        assertThatThrownBy(() -> segment.append(record("failed"))).hasMessage("No space left on device");

        Segment.AppendResult after = segment.append(record("after"));
        assertThat(segment.readRecord(after.offset(), after.length()).key()).isEqualTo(Key.of("after"));
        segment.close();

        try (KVStore store = KVStore.open(dir)) {
            assertThat(store.count()).isEqualTo(2);
            assertThat(store.get("before")).contains("v");
            assertThat(store.get("after")).contains("v");
        }
    }

    @Test
    @DisplayName("If the half record can't be removed, nothing is written behind it")
    void failedWriteAndFailedTruncate() throws IOException {
        segment.append(record("before"));
        channel.failWrite = true;
        channel.failTruncate = true;
        assertThatThrownBy(() -> segment.append(record("failed"))).hasMessage("No space left on device");
        assertThatThrownBy(() -> segment.append(record("after"))).isInstanceOf(IOException.class);
        segment.close();

        try (KVStore store = KVStore.open(dir)) {
            assertThat(store.count()).isEqualTo(1);
            assertThat(store.get("before")).contains("v");
        }
    }

    @Test
    @DisplayName("After a failed fsync nothing is written or reported as synced any more")
    void failedForce() throws IOException {
        Segment.AppendResult before = segment.append(record("before"));
        channel.failForce = true;
        assertThatThrownBy(() -> segment.force(false)).hasMessage("Input/output error");

        // The disk works again, but the kernel may have dropped the data of the failed fsync.
        assertThatThrownBy(() -> segment.force(false)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> segment.append(record("after"))).isInstanceOf(IOException.class);
        assertThat(segment.readRecord(before.offset(), before.length()).key()).isEqualTo(Key.of("before"));
        segment.close();
    }

    @Test
    @DisplayName("A sync on a file that was closed by an interrupt is not reported as done")
    void forceAfterInterrupt() throws IOException {
        Segment real = Segment.open(dir, 2, false);
        real.append(record("acknowledged after the sync"));
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> real.append(record("other"))).isInstanceOf(ClosedByInterruptException.class);
        } finally {
            Thread.interrupted(); // clears the flag again
        }
        assertThatThrownBy(() -> real.force(false)).isInstanceOf(IOException.class);
        real.close();
    }

    private static ByteBuffer record(String key) {
        return RecordCodec.encode(LogRecord.put(Key.of(key), "v".getBytes(StandardCharsets.UTF_8), 1));
    }

    /** Passes everything on to a real file, except for the next call that is told to fail. */
    private static final class FaultyChannel extends FileChannel {
        private final FileChannel file;
        private boolean failWrite;
        private boolean failTruncate;
        private boolean failForce;

        FaultyChannel(FileChannel file) { this.file = file; }

        @Override public int write(ByteBuffer src) throws IOException {
            if (!failWrite) return file.write(src);
            failWrite = false;
            file.write(src.duplicate().limit(src.position() + src.remaining() / 2));
            throw new IOException("No space left on device");
        }

        @Override public FileChannel truncate(long size) throws IOException {
            if (failTruncate) throw new IOException("Input/output error");
            file.truncate(size);
            return this;
        }

        @Override public void force(boolean metaData) throws IOException {
            if (failForce) {
                failForce = false;
                throw new IOException("Input/output error");
            }
            file.force(metaData);
        }

        @Override public int read(ByteBuffer dst) throws IOException { return file.read(dst); }
        @Override public int read(ByteBuffer dst, long pos) throws IOException { return file.read(dst, pos); }
        @Override public long read(ByteBuffer[] dsts, int off, int len) throws IOException { return file.read(dsts, off, len); }
        @Override public int write(ByteBuffer src, long pos) throws IOException { return file.write(src, pos); }
        @Override public long write(ByteBuffer[] srcs, int off, int len) throws IOException { return file.write(srcs, off, len); }
        @Override public long position() throws IOException { return file.position(); }
        @Override public FileChannel position(long pos) throws IOException { file.position(pos); return this; }
        @Override public long size() throws IOException { return file.size(); }
        @Override public long transferTo(long pos, long n, WritableByteChannel to) throws IOException { return file.transferTo(pos, n, to); }
        @Override public long transferFrom(ReadableByteChannel from, long pos, long n) throws IOException { return file.transferFrom(from, pos, n); }
        @Override public MappedByteBuffer map(MapMode mode, long pos, long size) throws IOException { return file.map(mode, pos, size); }
        @Override public FileLock lock(long pos, long size, boolean shared) throws IOException { return file.lock(pos, size, shared); }
        @Override public FileLock tryLock(long pos, long size, boolean shared) throws IOException { return file.tryLock(pos, size, shared); }
        @Override protected void implCloseChannel() throws IOException { file.close(); }
    }
}

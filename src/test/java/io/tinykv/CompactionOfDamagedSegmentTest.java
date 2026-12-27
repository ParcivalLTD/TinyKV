package io.tinykv;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CompactionOfDamagedSegmentTest {

    @Test
    @DisplayName("A damaged record stops the compaction, the records behind it are not deleted")
    void damagedRecordStopsCompaction(@TempDir Path dir) throws IOException {
        try (KVStore store = KVStore.open(dir)) {
            for (int i = 0; i < 10; i++) store.put("k" + i, "value" + i);
            // Every record is 22 + 2 + 6 bytes long. Damage the value of k3.
            try (FileChannel file = FileChannel.open(dir.resolve(Segment.fileNameFor(1)), StandardOpenOption.WRITE)) {
                file.write(ByteBuffer.wrap(new byte[]{'X'}), 3 * 30 + 25);
            }

            assertThatThrownBy(store::compact).isInstanceOf(StorageException.class);

            assertThatThrownBy(() -> store.get("k3")).isInstanceOf(StorageException.class);
            for (int i = 0; i < 10; i++) {
                if (i != 3) assertThat(store.get("k" + i)).contains("value" + i);
            }
            store.put("new", "v");
            assertThat(store.get("new")).contains("v");
        }
    }
}

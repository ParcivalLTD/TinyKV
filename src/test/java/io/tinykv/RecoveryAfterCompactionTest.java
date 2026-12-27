package io.tinykv;

import io.tinykv.Record.Hint;
import io.tinykv.Record.Key;
import io.tinykv.Record.LogRecord;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Restarts and crashes after a compaction. The compacted segment used to get a higher id than the
 * active one. Recovery takes the highest id for the newest data, so it got the order wrong.
 */
class RecoveryAfterCompactionTest {

    @Test
    @DisplayName("Writes after a compaction and a restart survive the next restart")
    void writesAfterCompactionSurvive(@TempDir Path dir) throws IOException {
        try (KVStore store = KVStore.open(dir)) {
            store.put("old", "1");
            store.compact();
        }
        try (KVStore store = KVStore.open(dir)) {
            store.put("old", "2");
            store.put("new", "3");
        }
        try (KVStore store = KVStore.open(dir)) {
            assertThat(store.get("old")).contains("2");
            assertThat(store.get("new")).contains("3");
        }
    }

    @Test
    @DisplayName("A torn write after a compaction is truncated like any other")
    void tornWriteAfterCompaction(@TempDir Path dir) throws IOException {
        String active;
        try (KVStore store = KVStore.open(dir)) {
            store.put("a", "1");
            store.compact();
            Map<String, byte[]> before = snapshot(dir);
            store.put("b", "2");
            active = changedFile(before, snapshot(dir));
        }
        Files.write(dir.resolve(active), new byte[]{RecordCodec.DATA_MAGIC, 1, 2, 3}, StandardOpenOption.APPEND);

        try (KVStore store = KVStore.open(dir)) {
            assertThat(store.get("a")).contains("1");
            assertThat(store.get("b")).contains("2");
        }
    }

    @Test
    @DisplayName("A deleted key stays deleted if a crash interrupts the cleanup of a compaction")
    void crashDuringCleanup(@TempDir Path dir, @TempDir Path crashed) throws IOException {
        Map<String, byte[]> sources;
        Map<String, byte[]> after;
        try (KVStore store = KVStore.open(dir)) {
            store.put("deleted", "x");
            store.put("kept", "y");
            store.compact();
            store.delete("deleted");
            sources = snapshot(dir);
            store.compact();
            after = snapshot(dir);
        }

        // The old segments are deleted one after the other. Stop after each of them.
        List<String> segments = sources.keySet().stream().filter(f -> f.endsWith(".data")).toList();
        for (int deleted = 0; deleted <= segments.size(); deleted++) {
            Path state = Files.createDirectory(crashed.resolve("after-" + deleted));
            write(state, after);
            for (String data : segments.subList(deleted, segments.size())) {
                String hint = data.replace(".data", ".hint");
                Files.write(state.resolve(data), sources.get(data));
                if (sources.containsKey(hint)) Files.write(state.resolve(hint), sources.get(hint));
            }
            try (KVStore store = KVStore.open(state)) {
                assertThat(store.get("deleted")).as("%d of %d segments deleted", deleted, segments.size()).isEmpty();
                assertThat(store.get("kept")).contains("y");
            }
        }
    }

    @Test
    @DisplayName("A half-written compacted segment is thrown away")
    void crashDuringCopy(@TempDir Path dir) throws IOException {
        try (KVStore store = KVStore.open(dir)) {
            store.put("a", "1");
        }
        Path leftover = dir.resolve("segment_0000000002.data.tmp");
        Files.write(leftover, new byte[]{RecordCodec.DATA_MAGIC, 1, 2, 3});

        try (KVStore store = KVStore.open(dir)) {
            assertThat(store.get("a")).contains("1");
        }
        assertThat(leftover).doesNotExist();
    }

    @Test
    @DisplayName("Opens directories from before the fix, including the writes that were hidden")
    void oldDirectoryLayout(@TempDir Path dir) throws IOException {
        // Segment 3 is the compacted one. The old version kept appending to it after a restart,
        // but its hint file only knows the first record.
        write(dir, "segment_0000000002.data", record("overwritten", "new", 20), record("b", "1", 21));
        ByteBuffer compacted = record("overwritten", "old", 10);
        int length = compacted.remaining();
        write(dir, "segment_0000000003.data", compacted, record("hidden", "2", 30));
        write(dir, "segment_0000000003.hint", RecordCodec.encodeHint(new Hint(10, Key.of("overwritten"), 3, 0, length)));

        for (int restart = 0; restart < 2; restart++) {
            try (KVStore store = KVStore.open(dir)) {
                assertThat(store.get("hidden")).contains("2");
                assertThat(store.get("overwritten")).contains("new");
                assertThat(store.get("b")).contains("1");
                store.compact();
            }
        }
    }

    private static ByteBuffer record(String key, String value, long timestamp) {
        return RecordCodec.encode(LogRecord.put(Key.of(key), value.getBytes(StandardCharsets.UTF_8), timestamp));
    }

    private static void write(Path dir, String file, ByteBuffer... records) throws IOException {
        try (var channel = Files.newByteChannel(dir.resolve(file), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            for (ByteBuffer r : records) channel.write(r);
        }
    }

    private static void write(Path dir, Map<String, byte[]> files) throws IOException {
        for (var e : files.entrySet()) Files.write(dir.resolve(e.getKey()), e.getValue());
    }

    private static Map<String, byte[]> snapshot(Path dir) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.toList()) files.put(p.getFileName().toString(), Files.readAllBytes(p));
        }
        return files;
    }

    private static String changedFile(Map<String, byte[]> before, Map<String, byte[]> after) {
        return after.keySet().stream()
                .filter(f -> !before.containsKey(f) || before.get(f).length != after.get(f).length)
                .findFirst().orElseThrow();
    }
}

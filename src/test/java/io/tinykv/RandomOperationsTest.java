package io.tinykv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Does random things to a store and to a HashMap and compares the two. Every run is repeatable from
 * its seed. More runs: -Dtinykv.seeds=10000
 */
class RandomOperationsTest {

    private static final int SEEDS = Integer.getInteger("tinykv.seeds", 100);
    private static final int KEYS = 12;

    @Test
    @DisplayName("Behaves like a HashMap, across restarts, crashes, compactions and clock changes")
    void behavesLikeAHashMap(@TempDir Path dir) throws IOException {
        for (int seed = 0; seed < SEEDS; seed++) {
            run(Files.createDirectory(dir.resolve("seed" + seed)), seed);
        }
    }

    private static void run(Path dir, int seed) throws IOException {
        Random random = new Random(seed);
        AtomicLong clock = new AtomicLong(1_000_000);
        Config config = Config.builder(dir)
                .maxSegmentSizeBytes(1024)
                .syncPolicy(SyncPolicy.ASYNC_OS)
                .clock(clock::get)
                .build();
        Map<String, String> expected = new HashMap<>();
        KVStore store = KVStore.open(config);
        try {
            for (int step = 0; step < 400; step++) {
                String key = "k" + random.nextInt(KEYS);
                switch (random.nextInt(20)) {
                    case 0 -> store.compact();
                    case 1 -> {
                        store.close();
                        if (random.nextBoolean()) tearLastWrite(dir, random);
                        store = KVStore.open(config);
                    }
                    case 2 -> clock.addAndGet(random.nextInt(-50, 100));
                    case 3, 4, 5, 6 -> {
                        assertThat(store.delete(key)).as("seed %d, step %d, delete %s", seed, step, key)
                                .isEqualTo(expected.remove(key) != null);
                    }
                    default -> {
                        String value = "v" + step + "x".repeat(random.nextInt(60));
                        store.put(key, value);
                        expected.put(key, value);
                    }
                }
                for (int k = 0; k < KEYS; k++) {
                    assertThat(store.get("k" + k)).as("seed %d, step %d, k%d", seed, step, k)
                            .isEqualTo(Optional.ofNullable(expected.get("k" + k)));
                }
                assertThat(store.count()).as("seed %d, step %d, count", seed, step).isEqualTo(expected.size());
            }
        } finally {
            store.close();
        }
    }

    /** A power loss during the next write: only the first bytes of it reach the newest segment. */
    private static void tearLastWrite(Path dir, Random random) throws IOException {
        byte[] value = "never acknowledged".getBytes(StandardCharsets.UTF_8);
        byte[] record = RecordCodec.encode(Record.LogRecord.put(Record.Key.of("k0"), value, Long.MAX_VALUE)).array();
        byte[] torn = java.util.Arrays.copyOf(record, random.nextInt(1, record.length));
        try (Stream<Path> files = Files.list(dir)) {
            Path newest = files.filter(f -> f.toString().endsWith(".data")).max(Path::compareTo).orElseThrow();
            Files.write(newest, torn, StandardOpenOption.APPEND);
        }
    }
}

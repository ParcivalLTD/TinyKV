package io.tinykv;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Recovery used to go by the system clock alone. If two records of a key had the same timestamp, or
 * the later one had a smaller timestamp, a restart could bring back the older state.
 */
class TimestampOrderTest {

    private final AtomicLong clock = new AtomicLong(1_000);
    private Config config;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        config = Config.builder(dir).syncPolicy(SyncPolicy.ASYNC_OS).clock(clock::get).build();
    }

    @Test
    @DisplayName("A key that is deleted and written again in the same millisecond is still there after a restart")
    void deleteAndPutInTheSameMillisecond() throws IOException {
        try (KVStore store = KVStore.open(config)) {
            store.put("k", "old");
            store.delete("k");
            store.put("k", "new");
        }
        try (KVStore store = KVStore.open(config)) {
            assertThat(store.get("k")).contains("new");
        }
    }

    @Test
    @DisplayName("The last write wins after a restart, even if the clock went back in between")
    void clockGoesBack() throws IOException {
        try (KVStore store = KVStore.open(config)) {
            store.put("k", "old");
            clock.set(500);
            store.put("k", "new");
        }
        try (KVStore store = KVStore.open(config)) {
            assertThat(store.get("k")).contains("new");
        }
    }

    @Test
    @DisplayName("A delete works, even if the clock went back in between")
    void deleteAfterClockWentBack() throws IOException {
        try (KVStore store = KVStore.open(config)) {
            store.put("k", "v");
            clock.set(500);
            assertThat(store.delete("k")).isTrue();
            assertThat(store.get("k")).isEmpty();
        }
        try (KVStore store = KVStore.open(config)) {
            assertThat(store.get("k")).isEmpty();
        }
    }

    @Test
    @DisplayName("The clock may also go back while the store is closed")
    void clockGoesBackBetweenRuns() throws IOException {
        try (KVStore store = KVStore.open(config)) {
            store.put("k", "old");
            store.compact();
        }
        clock.set(500);
        try (KVStore store = KVStore.open(config)) {
            store.put("k", "new");
        }
        try (KVStore store = KVStore.open(config)) {
            assertThat(store.get("k")).contains("new");
        }
    }
}

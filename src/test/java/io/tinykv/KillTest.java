package io.tinykv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the store in a second process, lets it write and compact, kills it with SIGKILL and checks
 * that every acknowledged write is there. Then again with the same directory.
 * More rounds: -Dtinykv.kills=1000
 */
class KillTest {

    private static final int KILLS = Integer.getInteger("tinykv.kills", 10);
    private static final String DELETED = "deleted";

    @Test
    @DisplayName("No acknowledged write is lost if the process gets killed")
    void killedWhileWriting(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("data");
        Path journal = dir.resolve("journal");
        Map<String, String> state = new HashMap<>();
        Random random = new Random();
        long acknowledged = 0;

        for (int kill = 1; kill <= KILLS; kill++) {
            Files.deleteIfExists(journal);
            Process process = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("java.class.path"),
                    Writer.class.getName(), data.toString(), journal.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(dir.resolve("output").toFile())
                    .start();
            while (!Files.exists(journal) && process.isAlive()) Thread.sleep(1);
            Thread.sleep(random.nextInt(300));
            assertThat(process.isAlive()).as("the store must still run: %s", Files.readString(dir.resolve("output"))).isTrue();
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);

            // The last write of each thread may or may not have made it, all others must be there.
            Map<String, String> unacknowledged = new HashMap<>();
            for (String line : Files.readAllLines(journal)) {
                String[] entry = line.split(" ");
                if (entry.length < 3) continue;
                if (entry[0].equals("start")) {
                    unacknowledged.put(entry[1], entry[2]);
                } else {
                    unacknowledged.remove(entry[1]);
                    state.put(entry[1], entry[2]);
                    acknowledged++;
                }
            }

            try (KVStore store = KVStore.open(data)) {
                for (var e : unacknowledged.entrySet()) {
                    if (store.get(e.getKey()).orElse(DELETED).equals(e.getValue())) state.put(e.getKey(), e.getValue());
                }
                Map<String, String> actual = new HashMap<>();
                for (String key : state.keySet()) actual.put(key, store.get(key).orElse(DELETED));
                assertThat(actual).as("after kill %d", kill).isEqualTo(state);
            }
        }
        System.out.printf("%d kills, %d acknowledged writes, none lost%n", KILLS, acknowledged);
    }

    static final class Writer {
        public static void main(String[] args) throws IOException {
            KVStore store = KVStore.open(Config.builder(Path.of(args[0])).maxSegmentSizeBytes(16 * 1024).build());
            FileChannel journal = FileChannel.open(Path.of(args[1]), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            AtomicLong counter = new AtomicLong(System.currentTimeMillis() * 1000);

            for (int t = 0; t < 4; t++) {
                int id = t;
                new Thread(() -> {
                    Random random = new Random();
                    while (true) {
                        String key = id + ":" + random.nextInt(50);
                        boolean delete = random.nextInt(4) == 0;
                        String value = delete ? DELETED : String.valueOf(counter.incrementAndGet());
                        write(journal, "start " + key + " " + value + " \n");
                        if (delete) store.delete(key);
                        else store.put(key, value);
                        write(journal, "done " + key + " " + value + " \n");
                    }
                }).start();
            }
            new Thread(() -> {
                while (true) store.compact();
            }).start();
        }

        /** Not synced: written data survives a killed process, only not a power loss. */
        private static void write(FileChannel journal, String line) {
            try {
                journal.write(ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}

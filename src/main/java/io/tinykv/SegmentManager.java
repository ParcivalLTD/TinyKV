package io.tinykv;

import io.tinykv.Record.IndexEntry;
import io.tinykv.Record.LogRecord;
import io.tinykv.RecordCodec.HintReadResult;
import io.tinykv.RecordCodec.ReadResult;
import io.tinykv.StorageException.CorruptedRecordException;
import io.tinykv.StorageException.StorageClosedException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages active and sealed WAL segments, crash replay, and torn-write auto-recovery.
 */
public final class SegmentManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SegmentManager.class);
    private static final Pattern PATTERN = Pattern.compile("segment_(\\d{10})\\.data");

    private final Path dataDir;
    private final long maxSegmentSize;
    private final Index index;
    private final Map<Long, Segment> sealed = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(1);

    /**
     * Delete timestamps seen while replaying segments at startup. Only needed for directories from
     * older versions: there a compacted segment got a higher id than the active segment, so a stale
     * copy can be replayed after its delete. Checking against this map keeps deleted keys deleted.
     * If both have the same timestamp, the later record in the log wins, as in {@link Index}.
     */
    private final Map<Record.Key, Long> recoveredTombstones = new HashMap<>();
    private long newestTimestamp;

    private volatile Segment active;
    private volatile boolean closed;

    public SegmentManager(Path dataDir, long maxSegmentSize, Index index) {
        this.dataDir = dataDir;
        this.maxSegmentSize = maxSegmentSize;
        this.index = index;
    }

    public synchronized void initialize() throws IOException {
        Files.createDirectories(dataDir);
        deleteTemporaryFiles();
        List<Long> ids = discoverIds();

        if (ids.isEmpty()) {
            active = Segment.open(dataDir, 1L, false);
            syncDirectory();
            nextId.set(2L);
            return;
        }

        long lastId = ids.get(ids.size() - 1);
        nextId.set(lastId + 1);

        for (int i = 0; i < ids.size(); i++) {
            long id = ids.get(i);
            boolean isTail = (i == ids.size() - 1);

            Path hintPath = dataDir.resolve(Segment.hintFileNameFor(id));
            boolean hintLoaded = false;
            if (Files.exists(hintPath)) {
                try {
                    // Older versions could append to a segment after its hint was written. Those
                    // records are only in the data file, so a hint has to account for all of it.
                    hintLoaded = loadHint(hintPath) == Files.size(dataDir.resolve(Segment.fileNameFor(id)));
                    if (!hintLoaded) log.warn("Hint for segment {} is incomplete, falling back to data scan", id);
                } catch (Exception e) {
                    log.warn("Corrupted hint for segment {}, falling back to data scan", id);
                }
            }

            if (!hintLoaded) {
                recoverDataSegment(id, isTail);
            }

            if (isTail) {
                active = Segment.open(dataDir, id, false);
                if (active.size() >= maxSegmentSize) {
                    rotateActiveSegment();
                }
            } else {
                sealed.put(id, Segment.open(dataDir, id, true));
            }
        }
        recoveredTombstones.clear();
    }

    /** Returns how many bytes of the data file the hints account for. */
    private long loadHint(Path hintPath) throws IOException {
        long covered = 0;
        try (FileChannel ch = FileChannel.open(hintPath, StandardOpenOption.READ)) {
            long pos = 0;
            while (true) {
                HintReadResult res = RecordCodec.readHintAt(ch, pos);
                if (res instanceof HintReadResult.CleanEof) break;
                if (res instanceof HintReadResult.Success s) {
                    newestTimestamp = Math.max(newestTimestamp, s.hint().timestamp());
                    indexUnlessDeleted(s.hint().key(), new IndexEntry(s.hint().segmentId(), s.hint().offset(), s.hint().length(), s.hint().timestamp()));
                    covered += s.hint().length();
                    pos += s.bytesRead();
                } else if (res instanceof HintReadResult.Corrupted c) {
                    throw new CorruptedRecordException("Corrupted hint file: " + c.reason());
                }
            }
        }
        return covered;
    }

    private void indexUnlessDeleted(Record.Key key, IndexEntry entry) {
        Long deletedAt = recoveredTombstones.get(key);
        if (deletedAt != null && deletedAt > entry.timestamp()) return;
        index.putIfNewer(key, entry);
    }

    private void recoverDataSegment(long segId, boolean isTail) throws IOException {
        Path p = dataDir.resolve(Segment.fileNameFor(segId));
        try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long pos = 0;
            while (true) {
                ReadResult res = RecordCodec.readRecordAt(ch, pos);
                if (res instanceof ReadResult.CleanEof) break;
                if (res instanceof ReadResult.Success s) {
                    LogRecord rec = s.record();
                    newestTimestamp = Math.max(newestTimestamp, rec.timestamp());
                    if (rec.isTombstone()) {
                        recoveredTombstones.merge(rec.key(), rec.timestamp(), Math::max);
                        index.remove(rec.key(), rec.timestamp());
                    } else {
                        indexUnlessDeleted(rec.key(), new IndexEntry(segId, pos, s.bytesRead(), rec.timestamp()));
                    }
                    pos += s.bytesRead();
                } else if (res instanceof ReadResult.Corrupted c) {
                    if (isTail && c.isTornTail()) {
                        log.warn("Detected torn write at tail of segment {} at offset {}. Truncating to valid state.", segId, c.position());
                        ch.truncate(c.position());
                        ch.force(true);
                        break;
                    } else {
                        throw new CorruptedRecordException("Fatal data corruption in segment " + segId + " at " + c.position() + ": " + c.reason());
                    }
                }
            }
        }
    }

    public synchronized Segment rotateActiveSegment() throws IOException {
        checkOpen();
        active.force(false);
        active.markReadOnly();
        sealed.put(active.getSegmentId(), active);

        long newId = nextId.getAndIncrement();
        active = Segment.open(dataDir, newId, false);
        syncDirectory();
        return active;
    }

    /**
     * Starts a new active segment for the writes that come in during a compaction. Returns the id for
     * the compacted segment, which is the one before it. That way ids keep the order of the log: old
     * segments, compacted segment, new writes. Recovery relies on it.
     */
    public synchronized long rotateForCompaction() throws IOException {
        long compactedId = nextId.getAndIncrement();
        rotateActiveSegment();
        return compactedId;
    }

    /** The newest timestamp found at startup, 0 for an empty store. */
    public long getNewestTimestamp() { return newestTimestamp; }

    public Segment getActiveSegment() { checkOpen(); return active; }

    public Segment getSegment(long id) {
        checkOpen();
        if (active != null && active.getSegmentId() == id) return active;
        Segment s = sealed.get(id);
        if (s != null) return s;
        throw new IllegalArgumentException("Unknown segment id: " + id);
    }

    public boolean shouldRotate() {
        return active != null && active.size() >= maxSegmentSize;
    }

    public List<Segment> getSealedSegments() {
        checkOpen();
        List<Segment> list = new ArrayList<>(sealed.values());
        list.sort((a, b) -> Long.compare(a.getSegmentId(), b.getSegmentId()));
        return Collections.unmodifiableList(list);
    }

    /** Makes a freshly written compacted segment readable, before the index points at it. */
    public synchronized void registerCompactedSegment(long id) throws IOException {
        checkOpen();
        sealed.put(id, Segment.open(dataDir, id, true));
    }

    /**
     * Deletes the segments a compaction replaced, once the index no longer points at them. Oldest
     * first: if a crash stops this halfway, a tombstone must not be gone before the value it deletes.
     */
    public synchronized void removeCompactedSources(List<Segment> sources) throws IOException {
        checkOpen();
        for (Segment old : sources) {
            old.delete();
            sealed.remove(old.getSegmentId());
            Files.deleteIfExists(dataDir.resolve(Segment.hintFileNameFor(old.getSegmentId())));
        }
    }

    public long calculateTotalDiskSizeBytes() {
        long total = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dataDir)) {
            for (Path p : stream) {
                if (Files.isRegularFile(p)) total += Files.size(p);
            }
        } catch (IOException ignored) {}
        return total;
    }

    /** Until this is done, a power loss can undo that a file was created or renamed. */
    void syncDirectory() throws IOException {
        try (FileChannel dir = FileChannel.open(dataDir, StandardOpenOption.READ)) {
            dir.force(true);
        } catch (AccessDeniedException e) {
            // Java can't open directories on Windows.
        }
    }

    /** Left over if a crash interrupted a compaction. The old segments are all still there. */
    private void deleteTemporaryFiles() throws IOException {
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dataDir, "segment_*.tmp")) {
            for (Path p : s) Files.delete(p);
        }
    }

    private List<Long> discoverIds() throws IOException {
        List<Long> ids = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dataDir, "*.data")) {
            for (Path p : s) {
                Matcher m = PATTERN.matcher(p.getFileName().toString());
                if (m.matches()) ids.add(Long.parseLong(m.group(1)));
            }
        }
        Collections.sort(ids);
        return ids;
    }

    private void checkOpen() {
        if (closed) throw new StorageClosedException("SegmentManager is closed");
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            try {
                if (active != null) active.force(false);
            } finally {
                if (active != null) active.close();
                for (Segment s : sealed.values()) s.close();
                sealed.clear();
            }
        }
    }
}

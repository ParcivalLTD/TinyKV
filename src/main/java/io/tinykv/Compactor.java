package io.tinykv;

import io.tinykv.Record.Hint;
import io.tinykv.Record.IndexEntry;
import io.tinykv.Record.Key;
import io.tinykv.Record.LogRecord;
import io.tinykv.RecordCodec.ReadResult;
import io.tinykv.StorageException.CorruptedRecordException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Background garbage collector: purges dead records and generates companion .hint files.
 *
 * Compaction runs concurrently with writers, so it works in three phases:
 * <ol>
 *   <li>Copy every record that is live right now into a new segment, without touching the index.
 *       It's written to a temporary file and renamed once it's complete, so a crash never leaves
 *       half a segment behind.</li>
 *   <li>Register the new segment, so any index entry pointing at it can be read.</li>
 *   <li>Swap each copied key's index entry with a compare-and-set. If the key was overwritten or
 *       deleted during the copy, the swap fails and the newer state wins. Only then are the old
 *       segments deleted.</li>
 * </ol>
 */
public final class Compactor {

    private record Swap(Key key, IndexEntry before, IndexEntry after) {}

    private final Path dataDir;
    private final SegmentManager segmentManager;
    private final Index index;

    public Compactor(Path dataDir, SegmentManager segmentManager, Index index) {
        this.dataDir = dataDir;
        this.segmentManager = segmentManager;
        this.index = index;
    }

    /** Merges all segments older than {@code compactedId} into one with that id. */
    public synchronized void compact(long compactedId) throws IOException {
        List<Segment> sources = new ArrayList<>();
        for (Segment s : segmentManager.getSealedSegments()) {
            if (s.getSegmentId() < compactedId) sources.add(s);
        }
        if (sources.isEmpty()) return;

        Path dataPath = dataDir.resolve(Segment.fileNameFor(compactedId));
        Path hintPath = dataDir.resolve(Segment.hintFileNameFor(compactedId));
        Path temporary = dataDir.resolve(Segment.fileNameFor(compactedId) + ".tmp");
        List<Swap> swaps;

        try {
            // Phase 1: copy live records. The index still points at the old segments.
            swaps = copyLiveRecords(sources, temporary, compactedId);
            writeHints(hintPath, swaps);
            Files.move(temporary, dataPath, StandardCopyOption.ATOMIC_MOVE);
            segmentManager.syncDirectory();

            // Phase 2: make the new segment readable before any index entry points at it.
            segmentManager.registerCompactedSegment(compactedId);
        } catch (Exception e) {
            // The old segments are all still there and in use, so the new files can go.
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(dataPath);
            Files.deleteIfExists(hintPath);
            throw new IOException("Compaction failed: " + e.getMessage(), e);
        }

        // Phase 3: swap entries that are still unchanged.
        for (Swap swap : swaps) index.replaceIfUnchanged(swap.key(), swap.before(), swap.after());

        // Some records weren't copied because there is a newer one. It may not be synced yet, and
        // without it a power loss would leave neither of the two.
        segmentManager.getActiveSegment().force(false);
        segmentManager.removeCompactedSources(sources);
    }

    private List<Swap> copyLiveRecords(List<Segment> sources, Path target, long compactedId) throws IOException {
        List<Swap> swaps = new ArrayList<>();
        try (Segment compactedSegment = Segment.openFile(target, compactedId, false)) {
            for (Segment sourceSeg : sources) {
                long segId = sourceSeg.getSegmentId();
                FileChannel sourceChannel = sourceSeg.getChannel();
                long pos = 0;

                while (true) {
                    ReadResult res = RecordCodec.readRecordAt(sourceChannel, pos);
                    if (res instanceof ReadResult.CleanEof) break;
                    if (res instanceof ReadResult.Success s) {
                        LogRecord record = s.record();
                        Optional<IndexEntry> cur = index.get(record.key());
                        if (cur.isPresent() && cur.get().segmentId() == segId && cur.get().offset() == pos) {
                            Segment.AppendResult app = compactedSegment.append(RecordCodec.encode(record));
                            swaps.add(new Swap(record.key(), cur.get(),
                                    new IndexEntry(compactedId, app.offset(), app.length(), record.timestamp())));
                        }
                        pos += s.bytesRead();
                    } else if (res instanceof ReadResult.Corrupted c) {
                        // Going on and deleting this segment would lose every record behind this one.
                        throw new CorruptedRecordException("Segment " + segId + " at " + pos + ": " + c.reason());
                    }
                }
            }
            compactedSegment.force(false);
        }
        return swaps;
    }

    /**
     * Lists every copied record, even if its key was changed during the copy. That change is in a
     * later segment, so recovery replays it afterwards.
     */
    private static void writeHints(Path hintPath, List<Swap> swaps) throws IOException {
        try (FileChannel hintChannel = FileChannel.open(
                hintPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
        )) {
            for (Swap swap : swaps) {
                IndexEntry e = swap.after();
                ByteBuffer encHint = RecordCodec.encodeHint(
                        new Hint(e.timestamp(), swap.key(), e.segmentId(), e.offset(), e.length()));
                while (encHint.hasRemaining()) hintChannel.write(encHint);
            }
            hintChannel.force(false);
        }
    }
}

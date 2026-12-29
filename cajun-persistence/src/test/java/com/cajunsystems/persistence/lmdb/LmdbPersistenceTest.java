package com.cajunsystems.persistence.lmdb;

import com.cajunsystems.persistence.BatchedMessageJournal;
import com.cajunsystems.persistence.JournalEntry;
import com.cajunsystems.persistence.MessageJournal;
import com.cajunsystems.persistence.SnapshotEntry;
import com.cajunsystems.persistence.SnapshotStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lmdbjava.Dbi;
import org.lmdbjava.DbiFlags;
import org.lmdbjava.Env;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LmdbPersistenceTest {

    private static final long MAP_SIZE = 64L * 1024 * 1024;

    @TempDir
    Path dir;

    private LmdbPersistenceProvider provider;

    @BeforeEach
    void open() {
        provider = new LmdbPersistenceProvider(dir, MAP_SIZE);
    }

    @AfterEach
    void close() {
        provider.close();
    }

    private void reopen() {
        provider.close();
        open();
    }

    private static <T> T get(CompletableFuture<T> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }

    private static List<Long> range(long from, long to) {
        return LongStream.rangeClosed(from, to).boxed().toList();
    }

    private static List<Long> sequences(MessageJournal<?> journal, String actorId, long from) throws Exception {
        return get(journal.readFrom(actorId, from)).stream().map(JournalEntry::getSequenceNumber).toList();
    }

    private static List<String> messages(MessageJournal<String> journal, String actorId, long from) throws Exception {
        return get(journal.readFrom(actorId, from)).stream().map(JournalEntry::getMessage).toList();
    }

    @Test
    void appendedMessagesAreReadBackInOrderAfterReopening() throws Exception {
        MessageJournal<String> journal = provider.createMessageJournal("a");
        assertEquals(-1, get(journal.getHighestSequenceNumber("a")));
        List<Long> returned = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            returned.add(get(journal.append("a", "m" + i)));
        }
        assertEquals(range(0, 119), returned);

        reopen();
        journal = provider.createMessageJournal("a");
        assertEquals(119, get(journal.getHighestSequenceNumber("a")));
        assertEquals(IntStream.range(0, 120).mapToObj(i -> "m" + i).toList(), messages(journal, "a", 0));
        assertEquals(range(9, 119), sequences(journal, "a", 9));
        assertEquals(List.of(), sequences(journal, "a", 120));
        assertEquals(120, get(journal.append("a", "next")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"b", "A", "a:seq:5", "aa", "a:snapshot:", "\u00e9"})
    void actorsInOneStoreDoNotAffectEachOther(String other) throws Exception {
        MessageJournal<String> a = provider.createMessageJournal("a");
        MessageJournal<String> b = provider.createMessageJournal(other);
        for (int i = 0; i < 12; i++) {
            assertEquals(i, get(a.append("a", "a" + i)));
            assertEquals(i, get(b.append(other, "b" + i)));
        }
        get(a.truncateBefore("a", 10));
        assertEquals(List.of("a10", "a11"), messages(a, "a", 0));
        assertEquals(IntStream.range(0, 12).mapToObj(i -> "b" + i).toList(), messages(b, other, 0));

        SnapshotStore<String> as = provider.createSnapshotStore("a");
        SnapshotStore<String> bs = provider.createSnapshotStore(other);
        get(as.saveSnapshot("a", "a-state", 1));
        get(bs.saveSnapshot(other, "b-state", 2));
        get(as.deleteSnapshots("a"));
        assertTrue(get(as.getLatestSnapshot("a")).isEmpty());
        assertEquals("b-state", get(bs.getLatestSnapshot(other)).orElseThrow().getState());
    }

    @Test
    void truncationRemovesOnlyEntriesBeforeTheGivenSequence() throws Exception {
        MessageJournal<String> journal = provider.createMessageJournal("a");
        for (int i = 0; i < 25; i++) {
            get(journal.append("a", "m" + i));
        }
        get(journal.truncateBefore("a", 0));
        assertEquals(range(0, 24), sequences(journal, "a", 0));
        get(journal.truncateBefore("a", 9));
        assertEquals(range(9, 24), sequences(journal, "a", 0));
        get(journal.truncateBefore("a", 20));
        assertEquals(range(20, 24), sequences(journal, "a", 0));
        assertEquals(25, get(journal.append("a", "next")));
        get(journal.truncateBefore("a", Long.MAX_VALUE));
        assertEquals(List.of(), sequences(journal, "a", 0));
    }

    @Test
    void batchesContinueTheSequence() throws Exception {
        BatchedMessageJournal<String> journal = provider.createBatchedMessageJournalSerializable("a", 100, 10);
        assertEquals(range(0, 14), get(journal.appendBatch("a", IntStream.range(0, 15).mapToObj(i -> "m" + i).toList())));
        assertEquals(15, get(journal.append("a", "m15")));
        assertEquals(range(16, 17), get(journal.appendBatch("a", List.of("m16", "m17"))));
        assertEquals(IntStream.range(0, 18).mapToObj(i -> "m" + i).toList(), messages(journal, "a", 0));
    }

    @Test
    void largeJournalsCanBeReadAndTruncated() throws Exception {
        List<String> actorIds = List.of("a", "b", "c");
        List<String> messages = IntStream.range(0, 5000).mapToObj(i -> "m" + i).toList();
        for (String id : actorIds) {
            get(provider.<String>createBatchedMessageJournalSerializable(id, 100, 10).appendBatch(id, messages));
        }
        get(provider.createMessageJournal("b").truncateBefore("b", 3000));
        reopen();
        assertEquals(messages, messages(provider.createMessageJournal("a"), "a", 0));
        assertEquals(messages.subList(3000, 5000), messages(provider.createMessageJournal("b"), "b", 0));
        assertEquals(messages, messages(provider.createMessageJournal("c"), "c", 0));
    }

    @Test
    void concurrentAppendsGetDistinctSequences() throws Exception {
        BatchedMessageJournal<String> journal = provider.createBatchedMessageJournalSerializable("a", 100, 10);
        List<CompletableFuture<?>> appends = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            appends.add(journal.append("a", "m"));
            appends.add(journal.appendBatch("a", List.of("x", "y")));
        }
        for (CompletableFuture<?> append : appends) {
            get(append);
        }
        assertEquals(range(0, 299), sequences(journal, "a", 0));
    }

    @Test
    void theLatestSnapshotHasTheHighestSequence() throws Exception {
        LmdbSnapshotStore<String> store = (LmdbSnapshotStore<String>) (SnapshotStore<?>) provider.<String>createSnapshotStore("a");
        assertTrue(get(store.getLatestSnapshot("a")).isEmpty());
        for (long sequence : new long[]{-1, 8, 9, 10, 11, 100}) {
            get(store.saveSnapshot("a", "state@" + sequence, sequence));
            assertEquals("state@" + sequence, get(store.getLatestSnapshot("a")).orElseThrow().getState());
        }
        // The default is to keep the last 3
        assertEquals(List.of(10L, 11L, 100L),
                store.getAllSnapshots().stream().map(SnapshotEntry::getSequenceNumber).toList());
        assertTrue(store.getSnapshotAtOrBefore(9).isEmpty());
        assertEquals(10, store.getSnapshotAtOrBefore(10).orElseThrow().getSequenceNumber());
        assertEquals(11, store.getSnapshotAtOrBefore(99).orElseThrow().getSequenceNumber());
        assertEquals(100, store.getSnapshotAtOrBefore(1000).orElseThrow().getSequenceNumber());
    }

    /** Writes a record the way versions up to 0.4.0 did. */
    private void putLegacy(String database, String key, Object value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        putLegacy(database, key, bytes.toByteArray());
    }

    private void putLegacy(String database, String key, byte[] value) {
        try (Env<ByteBuffer> env = Env.create().setMapSize(MAP_SIZE).setMaxDbs(10).open(dir.toFile())) {
            Dbi<ByteBuffer> db = env.openDbi(database, DbiFlags.MDB_CREATE);
            byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
            db.put(ByteBuffer.allocateDirect(keyBytes.length).put(keyBytes).flip(),
                    ByteBuffer.allocateDirect(value.length).put(value).flip());
        }
    }

    @Test
    void anUnreadableSnapshotFromAnOlderVersionDoesNotHideAReadableOne() throws Exception {
        provider.close();
        byte[] unreadable = {1, 2, 3};
        putLegacy("snapshots", "actor:a:snapshot:0", unreadable);
        putLegacy("snapshots", "actor:a:snapshot:9", new SnapshotEntry<>("a", "good", 9));
        putLegacy("snapshots", "actor:b:snapshot:0", unreadable);
        open();

        assertEquals("good", get(provider.<String>createSnapshotStore("a").getLatestSnapshot("a")).orElseThrow().getState());
        // With nothing readable, it must not look as if there were no snapshot
        assertThrows(ExecutionException.class, () -> get(provider.createSnapshotStore("b").getLatestSnapshot("b")));
    }

    @Test
    void aStoreFromAnOlderVersionKeepsItsLatestSnapshot() throws Exception {
        provider.close();
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        for (long sequence : new long[]{8, 9, 10}) {
            putLegacy("journal", "actor:a:seq:" + sequence, new JournalEntry<>(sequence, "a", "old"));
            putLegacy("snapshots", "actor:a:snapshot:" + sequence,
                    new SnapshotEntry<>("a", "state@" + sequence, sequence, start.plusSeconds(sequence)));
        }
        putLegacy("journal", "actor:a:seq:5:seq:77", new JournalEntry<>(77L, "a:seq:5", "other actor"));
        open();

        MessageJournal<String> journal = provider.createMessageJournal("a");
        SnapshotStore<String> snapshots = provider.createSnapshotStore("a");
        SnapshotEntry<String> latest = get(snapshots.getLatestSnapshot("a")).orElseThrow();
        assertEquals("state@10", latest.getState());

        // Old entries may be incomplete, so they are not replayed, but new ones come after the snapshot
        assertEquals(List.of(), sequences(journal, "a", 0));
        assertEquals(10, get(journal.getHighestSequenceNumber("a")));
        assertEquals(11, get(journal.append("a", "new")));
        assertEquals(List.of("new"), messages(journal, "a", latest.getSequenceNumber() + 1));

        get(snapshots.saveSnapshot("a", "state@11", 11));
        assertEquals("state@11", get(snapshots.getLatestSnapshot("a")).orElseThrow().getState());

        get(snapshots.deleteSnapshots("a"));
        get(journal.truncateBefore("a", Long.MAX_VALUE));
        assertTrue(get(snapshots.getLatestSnapshot("a")).isEmpty());
        assertEquals(-1, get(journal.getHighestSequenceNumber("a")));
        assertEquals(77, get(provider.createMessageJournal("a:seq:5").getHighestSequenceNumber("a:seq:5")));
    }
}

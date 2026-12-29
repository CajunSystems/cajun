package com.cajunsystems;

import com.cajunsystems.handler.StatefulHandler;
import com.cajunsystems.persistence.BatchedMessageJournal;
import com.cajunsystems.persistence.SnapshotStore;
import com.cajunsystems.persistence.lmdb.LmdbPersistenceProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stateful actor gets its state back from LMDB. */
class StatefulActorLmdbTest {

    private static final long MAP_SIZE = 64L * 1024 * 1024;

    @TempDir
    Path dir;

    /** Adds up the numbers it receives. Any other message asks for the sum. */
    public static class Sum implements StatefulHandler<Integer, Object> {
        @Override
        public Integer receive(Object message, Integer state, ActorContext context) {
            if (message instanceof Integer number) {
                return state + number;
            }
            context.getSender().ifPresent(sender -> context.tell(sender, state));
            return state;
        }
    }

    private static int sumAfterSending(ActorSystem system, LmdbPersistenceProvider provider, int messages) throws Exception {
        BatchedMessageJournal<Object> journal = provider.createBatchedMessageJournal("sum");
        SnapshotStore<Integer> snapshots = provider.createSnapshotStore("sum");
        Pid actor = system.statefulActorOf(new Sum(), 0).withId("sum").withPersistence(journal, snapshots).spawn();
        for (int i = 0; i < messages; i++) {
            actor.tell(1);
        }
        CompletableFuture<Integer> sum = system.ask(actor, "sum", Duration.ofSeconds(10));
        return sum.get(10, TimeUnit.SECONDS);
    }

    @Test
    void recoversFromTheJournalWithoutACleanStop() throws Exception {
        LmdbPersistenceProvider provider = new LmdbPersistenceProvider(dir, MAP_SIZE);
        ActorSystem first = new ActorSystem();
        ActorSystem second = new ActorSystem();
        try {
            assertEquals(25, sumAfterSending(first, provider, 25));
            // With no snapshot, everything has to come from the journal
            SnapshotStore<Integer> snapshots = provider.createSnapshotStore("sum");
            assertTrue(snapshots.getLatestSnapshot("sum").get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(25, sumAfterSending(second, provider, 0));
        } finally {
            first.shutdown();
            second.shutdown();
            provider.close();
        }
    }

    @Test
    void keepsItsStateOverSeveralRestarts() throws Exception {
        for (int run = 1; run <= 3; run++) {
            LmdbPersistenceProvider provider = new LmdbPersistenceProvider(dir, MAP_SIZE);
            ActorSystem system = new ActorSystem();
            try {
                assertEquals(130 * run, sumAfterSending(system, provider, 130));
            } finally {
                system.shutdown();
                provider.close();
            }
        }
    }
}

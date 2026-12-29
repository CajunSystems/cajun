package com.cajunsystems;

import com.cajunsystems.handler.StatefulHandler;
import com.cajunsystems.persistence.JournalEntry;
import com.cajunsystems.persistence.MockBatchedMessageJournal;
import com.cajunsystems.persistence.MockSnapshotStore;
import com.cajunsystems.persistence.RetryStrategy;
import com.cajunsystems.runtime.persistence.BatchedFileMessageJournal;
import com.cajunsystems.runtime.persistence.FileSnapshotStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stateful actor handles one message at a time, in the order they were sent (issue 39). */
class StatefulActorOrderingTest {

    @TempDir
    Path dir;

    private ActorSystem system;

    @BeforeEach
    void setUp() {
        system = new ActorSystem();
    }

    @AfterEach
    void tearDown() {
        system.shutdown();
    }

    /** Appends each message to the state and records the order and overlap of handler runs. */
    private static class Recorder implements StatefulHandler<List<Integer>, Integer> {
        final List<Integer> received = new CopyOnWriteArrayList<>();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        volatile List<Integer> state = List.of();
        volatile long workMs = 0;

        @Override
        public List<Integer> receive(Integer message, List<Integer> state, ActorContext context) {
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                if (workMs > 0) {
                    Thread.sleep(workMs);
                }
                List<Integer> next = new java.util.ArrayList<>(state);
                next.add(message);
                this.state = next;
                received.add(message);
                return next;
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                active.decrementAndGet();
            }
        }
    }

    private Pid spawnWithFiles(Recorder handler, String id) {
        return system.statefulActorOf(handler, List.<Integer>of()).withId(id)
                .withPersistence(new BatchedFileMessageJournal<>(dir.resolve("journal")),
                        new FileSnapshotStore<>(dir.resolve("snapshots")))
                .spawn();
    }

    @Test
    void messagesAreHandledOneAtATimeAndInOrder() throws Exception {
        Recorder handler = new Recorder();
        handler.workMs = 2;
        // Sent at once, so the first ones arrive before the state is initialized
        Pid pid = spawnWithFiles(handler, "ordered");
        List<Integer> sent = IntStream.range(0, 250).boxed().toList();
        sent.forEach(pid::tell);

        await(() -> handler.received.size() >= sent.size());
        assertEquals(sent, handler.received);
        assertEquals(sent, handler.state);
        assertEquals(1, handler.maxActive.get());

        // The journal has the same order, so a new actor recovers the same state
        List<JournalEntry<Integer>> journal = new BatchedFileMessageJournal<Integer>(dir.resolve("journal"))
                .readFrom("ordered", 200).get(5, TimeUnit.SECONDS);
        assertEquals(sent.subList(200, 250), journal.stream().map(JournalEntry::getMessage).toList());
        system.stopActor(pid);
        Recorder recovered = new Recorder();
        spawnWithFiles(recovered, "ordered").tell(250);
        await(() -> !recovered.state.isEmpty() && recovered.state.contains(250));
        assertEquals(IntStream.rangeClosed(0, 250).boxed().toList(), recovered.state);
    }

    /** Fails the first attempt at message 0. */
    private static class FlakyActor extends StatefulActor<Integer, Integer> {
        final List<Integer> handled = new CopyOnWriteArrayList<>();
        final CountDownLatch failed = new CountDownLatch(1);
        final AtomicBoolean fail = new AtomicBoolean(true);

        FlakyActor(ActorSystem system, MockBatchedMessageJournal<Integer> journal) {
            super(system, "flaky", 0, journal, new MockSnapshotStore<>());
        }

        @Override
        protected Integer processMessage(Integer state, Integer message) {
            if (message == 0 && fail.getAndSet(false)) {
                failed.countDown();
                throw new IllegalStateException("first attempt");
            }
            handled.add(message);
            return state + 1;
        }
    }

    @Test
    void laterMessagesWaitForARetry() throws Exception {
        FlakyActor actor = new FlakyActor(system, new MockBatchedMessageJournal<>());
        actor.withRetryStrategy(new RetryStrategy(3, 200, 200, 1.0, ex -> true));
        actor.start();
        for (int i = 0; i < 5; i++) {
            actor.tell(i);
        }
        await(() -> actor.handled.size() == 5);
        assertEquals(List.of(0, 1, 2, 3, 4), actor.handled);
        assertEquals(5, actor.getState());
        actor.stop();
    }

    @Test
    void aStoppedActorDoesNotRunPendingRetries() throws Exception {
        FlakyActor actor = new FlakyActor(system, new MockBatchedMessageJournal<>());
        actor.withRetryStrategy(new RetryStrategy(3, 300, 300, 1.0, ex -> true));
        actor.start();
        actor.tell(0);
        assertTrue(actor.failed.await(5, TimeUnit.SECONDS));
        actor.stop();
        Thread.sleep(600);
        assertEquals(List.of(), actor.handled);
    }

    @Test
    void anIdleActorDoesNotWaitForTheJournalBatchToFill() throws Exception {
        BatchedFileMessageJournal<Integer> journal = new BatchedFileMessageJournal<>(dir.resolve("journal"));
        journal.setMaxBatchDelayMs(60_000);
        Recorder handler = new Recorder();
        Pid pid = system.statefulActorOf(handler, List.<Integer>of()).withId("idle")
                .withPersistence(journal, new FileSnapshotStore<>(dir.resolve("snapshots"))).spawn();
        pid.tell(1);
        await(() -> handler.received.size() == 1);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), "Condition not met in time");
    }
}

package com.cajunsystems;

import com.cajunsystems.config.BackpressureConfig;
import com.cajunsystems.config.MailboxConfig;
import com.cajunsystems.persistence.MockBatchedMessageJournal;
import com.cajunsystems.persistence.MockSnapshotStore;
import com.cajunsystems.persistence.PersistenceTruncationConfig;
import com.cajunsystems.persistence.RetryStrategy;
import com.cajunsystems.persistence.SnapshotEntry;
import com.cajunsystems.persistence.TruncationCapableJournal;
import com.cajunsystems.runtime.persistence.BatchedFileMessageJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One failure must not lose a stateful actor's state or stop it handling later messages. */
class StatefulActorFailureTest {

    private ActorSystem system;

    @BeforeEach
    void setUp() {
        system = new ActorSystem();
    }

    @AfterEach
    void tearDown() {
        system.shutdown();
    }

    private interface Behaviour {
        void run(TestActor actor, Object message) throws Throwable;
    }

    /** Appends each integer it handles to its state. */
    private static class TestActor extends StatefulActor<List<Integer>, Object> {
        volatile Behaviour before = (actor, message) -> { };

        TestActor(ActorSystem system, String id, com.cajunsystems.persistence.BatchedMessageJournal<Object> journal,
                  MockSnapshotStore<List<Integer>> store) {
            super(system, id, List.of(), journal, store);
            withRetryStrategy(new RetryStrategy(2, 10, 10, 1.0, ex -> true));
        }

        @Override
        protected List<Integer> processMessage(List<Integer> state, Object message) {
            try {
                before.run(this, message);
            } catch (Throwable t) {
                TestActor.<RuntimeException>sneakyThrow(t);
            }
            if (!(message instanceof Integer number)) {
                return state;
            }
            List<Integer> next = new ArrayList<>(state);
            next.add(number);
            return next;
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> void sneakyThrow(Throwable t) throws E {
            throw (E) t;
        }
    }

    private TestActor actor(String id) {
        return new TestActor(system, id, new MockBatchedMessageJournal<>(), new MockSnapshotStore<>());
    }

    /** The actor's state, or an empty list if it is not initialized yet. */
    private static List<Integer> state(TestActor actor) {
        List<Integer> state = actor.getState();
        return state != null ? state : List.of();
    }

    private static void send(TestActor actor, int from, int to) {
        for (int i = from; i <= to; i++) {
            actor.tell(i);
        }
    }

    /** Snapshot store whose saves, after the initial one, wait for the gate. */
    private static class GatedStore extends MockSnapshotStore<List<Integer>> {
        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch saving = new CountDownLatch(1);

        @Override
        public CompletableFuture<Void> saveSnapshot(String actorId, List<Integer> state, long sequence) {
            if (state.isEmpty()) {
                return super.saveSnapshot(actorId, state, sequence);
            }
            saving.countDown();
            return CompletableFuture.runAsync(() -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }).thenCompose(v -> super.saveSnapshot(actorId, state, sequence));
        }
    }

    @Test
    void stopWaitsForASnapshotThatIsStillBeingSaved() throws Exception {
        GatedStore store = new GatedStore();
        TestActor actor = new TestActor(system, "saving", new MockBatchedMessageJournal<>(), store);
        actor.configureSnapshotStrategy(60_000, 3);
        actor.start();
        send(actor, 1, 3);
        assertTrue(store.saving.await(5, TimeUnit.SECONDS));

        Thread stopper = Thread.ofVirtual().start(actor::stop);
        assertTrue(!stopper.join(java.time.Duration.ofMillis(300)), "stop() returned before the snapshot was saved");
        store.gate.countDown();
        assertTrue(stopper.join(java.time.Duration.ofSeconds(5)));
        SnapshotEntry<List<Integer>> saved = store.getSnapshot("saving");
        assertEquals(List.of(1, 2, 3), saved.getState());
    }

    @Test
    void anErrorThrownByARetryDoesNotBlockLaterMessages() throws Exception {
        TestActor actor = actor("error");
        AtomicInteger attempts = new AtomicInteger();
        actor.before = (self, message) -> {
            if (message.equals(1)) {
                throw attempts.getAndIncrement() == 0 ? new IllegalStateException("first") : new AssertionError("retry");
            }
        };
        actor.start();
        send(actor, 1, 3);
        await(() -> state(actor).equals(List.of(2, 3)));
    }

    @Test
    void aFailingRetryPredicateDoesNotBlockLaterMessages() throws Exception {
        TestActor actor = actor("predicate");
        actor.withRetryStrategy(new RetryStrategy(2, 10, 10, 1.0, ex -> {
            throw new IllegalArgumentException("predicate");
        }));
        actor.before = (self, message) -> {
            if (message.equals(1)) {
                throw new IllegalStateException("handler");
            }
        };
        actor.start();
        send(actor, 1, 3);
        await(() -> state(actor).equals(List.of(2, 3)));
    }

    @Test
    void aMessageThatOverflowsTheStackWhenJournaledDoesNotBlockLaterMessages(@TempDir Path dir) throws Exception {
        TestActor actor = new TestActor(system, "deep", new BatchedFileMessageJournal<>(dir), new MockSnapshotStore<>());
        actor.start();
        Object nested = null;
        for (int i = 0; i < 200_000; i++) {
            nested = new Nested(nested);
        }
        actor.tell(nested);
        send(actor, 1, 2);
        await(() -> state(actor).equals(List.of(1, 2)));
    }

    private record Nested(Object inner) implements java.io.Serializable {
        @Override
        public String toString() {
            return "nested";
        }
    }

    @Test
    void anActorRecoversFromAFailedInitializationWhenRestarted() throws Exception {
        AtomicBoolean fail = new AtomicBoolean(true);
        MockSnapshotStore<List<Integer>> store = new MockSnapshotStore<>() {
            @Override
            public CompletableFuture<Optional<SnapshotEntry<List<Integer>>>> getLatestSnapshot(String actorId) {
                if (fail.getAndSet(false)) {
                    throw new IllegalStateException("store unavailable");
                }
                return super.getLatestSnapshot(actorId);
            }
        };
        TestActor actor = new TestActor(system, "init", new MockBatchedMessageJournal<>(), store);
        actor.withSupervisionStrategy(SupervisionStrategy.RESTART);
        actor.start();
        send(actor, 1, 4);
        await(() -> state(actor).contains(4));
        assertEquals(List.of(2, 3, 4), state(actor));
    }

    @Test
    void anInterruptFlagLeftByAHandlerDoesNotStopTheActor() throws Exception {
        TestActor actor = actor("interrupt");
        actor.before = (self, message) -> Thread.currentThread().interrupt();
        actor.start();
        send(actor, 1, 4);
        await(() -> state(actor).equals(List.of(1, 2, 3, 4)));
        actor.tell(5); // Now idle, so this one has to wake the loop
        await(() -> state(actor).equals(List.of(1, 2, 3, 4, 5)));
    }

    @Test
    void replayedMessagesNeverWaitOnAFullMailbox() throws Exception {
        system.shutdown();
        system = new ActorSystem(new com.cajunsystems.config.ThreadPoolFactory(), new BackpressureConfig(),
                new MailboxConfig().setInitialCapacity(2).setMaxCapacity(2));
        MockBatchedMessageJournal<Object> journal = new MockBatchedMessageJournal<>();
        for (int i = 0; i < 3; i++) {
            journal.append("replay", i).get(5, TimeUnit.SECONDS);
        }
        TestActor actor = new TestActor(system, "replay", journal, new MockSnapshotStore<>());
        actor.before = (self, message) -> {
            if (message instanceof Integer) {
                self.tell("note");
                self.tell("note");
            }
        };
        long start = System.nanoTime();
        actor.start();
        await(() -> state(actor).equals(List.of(0, 1, 2)));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
    }

    @Test
    void aSnapshotStoreThatThrowsDoesNotApplyAMessageTwice() throws Exception {
        MockSnapshotStore<List<Integer>> store = new MockSnapshotStore<>() {
            @Override
            public CompletableFuture<Void> saveSnapshot(String actorId, List<Integer> state, long sequence) {
                if (!state.isEmpty()) {
                    throw new IllegalStateException("store unavailable");
                }
                return super.saveSnapshot(actorId, state, sequence);
            }
        };
        TestActor actor = new TestActor(system, "throwing", new MockBatchedMessageJournal<>(), store);
        actor.configureSnapshotStrategy(60_000, 1);
        actor.start();
        send(actor, 1, 3);
        await(() -> state(actor).contains(3));
        assertEquals(List.of(1, 2, 3), state(actor));
    }

    /** Handles three messages, taking a snapshot after each with a store that fails in the given way. */
    private void assertAppliedOnce(String id, java.util.function.Supplier<CompletableFuture<Void>> save) throws Exception {
        MockSnapshotStore<List<Integer>> store = new MockSnapshotStore<>() {
            @Override
            public CompletableFuture<Void> saveSnapshot(String actorId, List<Integer> state, long sequence) {
                return state.isEmpty() ? super.saveSnapshot(actorId, state, sequence) : save.get();
            }
        };
        TestActor actor = new TestActor(system, id, new MockBatchedMessageJournal<>(), store);
        actor.configureSnapshotStrategy(60_000, 1);
        actor.start();
        send(actor, 1, 3);
        await(() -> state(actor).contains(3));
        assertEquals(List.of(1, 2, 3), state(actor));
    }

    @Test
    void aSnapshotStoreThatThrowsAnErrorDoesNotApplyAMessageTwice() throws Exception {
        assertAppliedOnce("store-error", () -> {
            throw new StackOverflowError("state too deep");
        });
    }

    @Test
    void aSnapshotStoreThatReturnsNullDoesNotApplyAMessageTwice() throws Exception {
        assertAppliedOnce("store-null", () -> null);
    }

    @Test
    void stopReturnsWhenASnapshotIsNeverSaved() throws Exception {
        MockSnapshotStore<List<Integer>> store = new MockSnapshotStore<>() {
            @Override
            public CompletableFuture<Void> saveSnapshot(String actorId, List<Integer> state, long sequence) {
                return state.size() == 1 ? new CompletableFuture<>() : super.saveSnapshot(actorId, state, sequence);
            }
        };
        TestActor actor = new TestActor(system, "stuck", new MockBatchedMessageJournal<>(), store);
        actor.setSnapshotWaitMs(200);
        actor.configureSnapshotStrategy(60_000, 1);
        actor.start();
        send(actor, 1, 1);
        await(() -> state(actor).size() == 1);
        actor.configureSnapshotStrategy(60_000, 100);
        send(actor, 2, 2);
        await(() -> state(actor).size() == 2);

        Thread stopper = Thread.ofVirtual().start(actor::stop);
        assertTrue(stopper.join(java.time.Duration.ofSeconds(5)), "stop() is stuck");
        // The state the stuck snapshot did not cover is still saved
        assertEquals(List.of(1, 2), store.getSnapshot("stuck").getState());
    }

    @Test
    void stoppingAnActorWhileItHandlesAMessageDoesNotEscalate() throws Exception {
        TestActor grandparent = actor("grandparent");
        grandparent.withSupervisionStrategy(SupervisionStrategy.STOP);
        grandparent.start();
        TestActor parent = actor("parent");
        parent.withSupervisionStrategy(SupervisionStrategy.ESCALATE);
        parent.setParent(grandparent);
        grandparent.addChild(parent);
        parent.start();
        TestActor child = actor("child");
        child.withRetryStrategy(new RetryStrategy(0, 10, 10, 1.0, ex -> true));
        child.withSupervisionStrategy(SupervisionStrategy.ESCALATE);
        child.setParent(parent);
        parent.addChild(child);
        CountDownLatch handling = new CountDownLatch(1);
        child.before = (self, message) -> {
            handling.countDown();
            Thread.sleep(10_000);
        };
        child.start();
        child.tell(1);
        assertTrue(handling.await(5, TimeUnit.SECONDS));

        child.stop();
        Thread.sleep(300);
        assertTrue(!child.isRunning(), "The child was restarted");
        assertTrue(parent.isRunning(), "The parent was stopped too");
    }

    @Test
    void truncationKeepsMessagesHandledWhileTheSnapshotWasSaved() throws Exception {
        List<Long> cutoffs = new CopyOnWriteArrayList<>();
        class Journal extends MockBatchedMessageJournal<Object> implements TruncationCapableJournal {
            @Override
            public CompletableFuture<Void> truncateBefore(String actorId, long sequence) {
                cutoffs.add(sequence);
                return super.truncateBefore(actorId, sequence);
            }
        }
        GatedStore store = new GatedStore();
        TestActor actor = new TestActor(system, "truncate", new Journal(), store);
        actor.setTruncationConfig(PersistenceTruncationConfig.builder().retainMessagesBehindSnapshot(0).build());
        actor.configureSnapshotStrategy(60_000, 5);
        actor.start();
        send(actor, 0, 7); // Sequences 0 to 7; the snapshot is taken at 4
        await(() -> state(actor).size() == 8);
        store.gate.countDown();
        await(() -> !cutoffs.isEmpty());
        assertEquals(List.of(4L), cutoffs);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), "Condition not met in time");
    }
}

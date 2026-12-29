package com.cajunsystems;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cajunsystems.backpressure.BackpressureSendOptions;
import com.cajunsystems.backpressure.BackpressureStrategy;
import com.cajunsystems.config.BackpressureConfig;
import com.cajunsystems.config.MailboxConfig;
import com.cajunsystems.config.ResizableMailboxConfig;
import com.cajunsystems.config.ThreadPoolFactory;
import com.cajunsystems.handler.Handler;
import com.cajunsystems.handler.StatefulHandler;
import com.cajunsystems.mailbox.LinkedMailbox;
import com.cajunsystems.mailbox.MpscMailbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** Delivery to full mailboxes, mailbox sizing, idle behaviour and per-actor cost. */
@Timeout(30)
class MailboxDeliveryTest {

    private ActorSystem system;

    @AfterEach
    void tearDown() {
        if (system != null) {
            system.shutdown();
        }
    }

    private ActorSystem systemWithMailbox(int maxCapacity) {
        system = new ActorSystem(new ThreadPoolFactory(), null, new MailboxConfig().setMaxCapacity(maxCapacity));
        return system;
    }

    private static <M> Handler<M> handler(BiConsumer<M, ActorContext> body) {
        return new Handler<>() {
            @Override
            public void receive(M message, ActorContext context) {
                body.accept(message, context);
            }
        };
    }

    /** Records messages; the first one blocks until released. */
    private static final class GatedHandler implements Handler<Integer> {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final List<Integer> received = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void receive(Integer message, ActorContext context) {
            entered.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            received.add(message);
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "condition not met in time");
            Thread.sleep(5);
        }
    }

    // --- tell on a full mailbox ---

    @Test
    void tellBeyondDefaultCapacityLosesNothing() throws Exception {
        system = new ActorSystem();
        GatedHandler handler = new GatedHandler();
        Pid pid = system.actorOf(handler).spawn();
        int count = 25_000;

        Thread sender = Thread.ofVirtual().start(() -> IntStream.range(0, count).forEach(pid::tell));
        handler.entered.await();
        await(() -> system.getActor(pid).getCurrentSize() == MailboxConfig.DEFAULT_MAX_CAPACITY);
        assertTrue(sender.isAlive(), "sender should be waiting for space");

        handler.gate.countDown();
        await(() -> handler.received.size() == count);
        assertEquals(IntStream.range(0, count).boxed().toList(), handler.received);
    }

    @Test
    void actorSendingToItselfNeitherBlocksNorLosesNorReorders() throws Exception {
        List<Integer> received = Collections.synchronizedList(new ArrayList<>());
        int count = 500;
        Pid pid = systemWithMailbox(4).<Integer>actorOf(handler((m, ctx) -> {
            if (m == -1) {
                IntStream.range(0, count).forEach(ctx::tellSelf);
            } else {
                received.add(m);
            }
        })).spawn();
        pid.tell(-1);
        await(() -> received.size() == count);
        assertEquals(IntStream.range(0, count).boxed().toList(), received);
    }

    @Test
    void senderGetsAnExceptionWhenNoSpaceAppears() {
        MailboxProcessor<Integer> processor = new MailboxProcessor<>("stuck", new LinkedMailbox<>(1), 1,
                (m, e) -> { }, null);
        processor.setSendTimeoutMs(100);
        processor.tell(1);
        MailboxFullException e = assertThrows(MailboxFullException.class, () -> processor.tell(2));
        assertEquals("stuck", e.getActorId());
    }

    @Test
    void stoppingTheActorReleasesWaitingSenders() throws Exception {
        GatedHandler handler = new GatedHandler();
        Pid pid = systemWithMailbox(1).actorOf(handler).spawn();
        pid.tell(0);
        handler.entered.await();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> senders = IntStream.range(0, 5).mapToObj(i -> Thread.ofVirtual()
                .uncaughtExceptionHandler((t, e) -> failure.set(e)).start(() -> pid.tell(i))).toList();
        await(() -> system.getActor(pid).getCurrentSize() == 1);
        system.stopActor(pid);
        for (Thread sender : senders) {
            assertTrue(sender.join(Duration.ofSeconds(5)), "sender still waiting on a stopped actor");
        }
        assertNull(failure.get());
    }

    @Test
    void askOnAFullMailboxGivesUpAtItsOwnTimeout() throws Exception {
        GatedHandler handler = new GatedHandler();
        Pid pid = systemWithMailbox(1).actorOf(handler).spawn();
        pid.tell(0);
        handler.entered.await();
        pid.tell(1);
        long start = System.nanoTime();
        var future = system.ask(pid, 2, Duration.ofMillis(200));
        assertThrows(ExecutionException.class, future::get);
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
        handler.gate.countDown();
    }

    @Test
    void delayedSendToAFullMailboxDoesNotHoldUpOtherTimers() throws Exception {
        GatedHandler stuck = new GatedHandler();
        CountDownLatch delivered = new CountDownLatch(1);
        Pid full = systemWithMailbox(1).actorOf(stuck).spawn();
        Pid other = system.<Integer>actorOf(handler((m, ctx) -> delivered.countDown())).spawn();
        full.tell(0);
        stuck.entered.await();
        full.tell(1);
        for (int i = 2; i < 12; i++) {
            full.tell(i, 10, TimeUnit.MILLISECONDS);
        }
        other.tell(0, 50, TimeUnit.MILLISECONDS);
        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        stuck.gate.countDown();
        await(() -> stuck.received.size() == 12);
        assertEquals(List.of(0, 1), stuck.received.subList(0, 2));
    }

    @Test
    void configuredDropStrategiesStillDrop() throws Exception {
        systemWithMailbox(2);
        GatedHandler dropNew = new GatedHandler();
        GatedHandler dropOldest = new GatedHandler();
        Pid newPid = system.actorOf(dropNew).withBackpressureConfig(
                new BackpressureConfig().setStrategy(BackpressureStrategy.DROP_NEW)).spawn();
        Pid oldPid = system.actorOf(dropOldest).withBackpressureConfig(
                new BackpressureConfig().setStrategy(BackpressureStrategy.DROP_OLDEST)).spawn();
        newPid.tell(0);
        oldPid.tell(0);
        dropNew.entered.await();
        dropOldest.entered.await();
        for (int i = 1; i <= 5; i++) {
            newPid.tell(i);
            oldPid.tell(i);
        }
        dropNew.gate.countDown();
        dropOldest.gate.countDown();
        await(() -> dropNew.received.size() == 3 && dropOldest.received.size() == 3);
        assertEquals(List.of(0, 1, 2), dropNew.received);
        assertEquals(List.of(0, 4, 5), dropOldest.received);
    }

    // --- senders that must not wait ---

    @Test
    void actorsFloodingEachOtherDoNotDeadlock() throws Exception {
        systemWithMailbox(8);
        AtomicInteger handled = new AtomicInteger();
        AtomicReference<Pid> a = new AtomicReference<>();
        AtomicReference<Pid> b = new AtomicReference<>();
        // Every message fans out to two for the other actor until its depth runs out
        a.set(system.<Integer>actorOf(handler((m, ctx) -> {
            handled.incrementAndGet();
            if (m > 0) { b.get().tell(m - 1); b.get().tell(m - 1); }
        })).spawn());
        b.set(system.<Integer>actorOf(handler((m, ctx) -> {
            handled.incrementAndGet();
            if (m > 0) { a.get().tell(m - 1); a.get().tell(m - 1); }
        })).spawn());
        a.get().tell(12);
        await(() -> handled.get() == (1 << 13) - 1);
    }

    @Test
    void messagesFromOneActorStayInOrderPastTheLimit() throws Exception {
        systemWithMailbox(4);
        int count = 20_000;
        List<Integer> received = Collections.synchronizedList(new ArrayList<>());
        Pid target = system.<Integer>actorOf(handler((m, ctx) -> received.add(m))).spawn();
        Pid source = system.<Integer>actorOf(handler((m, ctx) ->
                IntStream.range(0, count).forEach(target::tell))).spawn();
        source.tell(0);
        await(() -> received.size() == count);
        assertEquals(IntStream.range(0, count).boxed().toList(), received);
    }

    @Test
    void statefulHandlerNeverWaitsOnAFullMailbox() throws Exception {
        systemWithMailbox(1);
        GatedHandler stuck = new GatedHandler();
        Pid full = system.actorOf(stuck).spawn();
        full.tell(0);
        stuck.entered.await();
        full.tell(1);
        CountDownLatch sent = new CountDownLatch(1);
        StatefulHandler<Integer, Integer> sender = (m, state, ctx) -> {
            IntStream.range(2, 10).forEach(full::tell);
            sent.countDown();
            return state;
        };
        system.statefulActorOf(sender, 0).withId("stateful-sender-" + System.nanoTime()).spawn().tell(0);
        assertTrue(sent.await(5, TimeUnit.SECONDS), "handler is waiting on a full mailbox");
        stuck.gate.countDown();
        await(() -> stuck.received.size() == 10);
    }

    @Test
    void tellWithOptionsHonoursItsOptionsOnAFullMailbox() throws Exception {
        system = new ActorSystem(new ThreadPoolFactory(), new BackpressureConfig(),
                new MailboxConfig().setMaxCapacity(1));
        GatedHandler handler = new GatedHandler();
        Pid pid = system.actorOf(handler).spawn();
        pid.tell(0);
        handler.entered.await();
        assertTrue(system.tellWithOptions(pid, 1, BackpressureSendOptions.nonBlocking()));

        long start = System.nanoTime();
        assertFalse(system.tellWithOptions(pid, 2, BackpressureSendOptions.nonBlocking()));
        assertFalse(system.tellWithOptions(pid, 3,
                BackpressureSendOptions.blockingWithTimeout(Duration.ofMillis(200))));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMs >= 200 && elapsedMs < 5_000, "took " + elapsedMs + " ms");

        handler.gate.countDown();
        assertTrue(system.tellWithOptions(pid, 4, BackpressureSendOptions.blockingWithTimeout(Duration.ofSeconds(5))));
        await(() -> handler.received.size() == 3);
        assertEquals(List.of(0, 1, 4), handler.received);
    }

    @Test
    void changingAThresholdKeepsTheOtherBackpressureSettings() {
        system = new ActorSystem(new ThreadPoolFactory(), new BackpressureConfig());
        Pid pid = system.<Integer>actorOf(handler((m, ctx) -> { })).withBackpressureConfig(
                new BackpressureConfig().setStrategy(BackpressureStrategy.DROP_NEW)).spawn();
        system.configureBackpressure(pid).withWarningThreshold(0.6f).apply();
        assertEquals(BackpressureStrategy.DROP_NEW,
                system.getActor(pid).getBackpressureManager().getStrategy());
        assertThresholds(pid, 0.6f, 0.8f, 0.2f);
    }

    @Test
    void thresholdsFromEveryRouteTakeEffect() {
        system = new ActorSystem(new ThreadPoolFactory(), new BackpressureConfig());
        Pid pid = system.<Integer>actorOf(handler((m, ctx) -> { })).withBackpressureConfig(new BackpressureConfig()
                .setWarningThreshold(0.85f).setCriticalThreshold(0.9f).setRecoveryThreshold(0.5f)).spawn();
        assertThresholds(pid, 0.85f, 0.9f, 0.5f);

        // Set directly on the manager: kept by a builder that changes something else
        system.getActor(pid).getBackpressureManager().setThresholds(0.55f, 0.75f, 0.35f);
        system.configureBackpressure(pid).withStrategy(BackpressureStrategy.DROP_OLDEST).apply();
        assertThresholds(pid, 0.55f, 0.75f, 0.35f);

        system.configureBackpressure(pid).withCriticalThreshold(0.95f).withRecoveryThreshold(0.4f).apply();
        assertThresholds(pid, 0.55f, 0.95f, 0.4f);

        // The watermarks are the same settings under another name
        system.configureBackpressure(pid).withHighWatermark(0.65f).withLowWatermark(0.3f).apply();
        assertThresholds(pid, 0.55f, 0.65f, 0.3f);
    }

    private void assertThresholds(Pid pid, float warning, float critical, float recovery) {
        var status = system.getBackpressureStatus(pid);
        assertEquals(List.of(warning, critical, recovery), List.of(status.getWarningThreshold(),
                status.getCriticalThreshold(), status.getRecoveryThreshold()));
    }

    // --- mailbox size ---

    @Test
    void actorsUseTheSystemMailboxSizeUnlessOverridden() {
        systemWithMailbox(100);
        StatefulHandler<Integer, Integer> stateful = (m, s, ctx) -> s;
        Pid plain = system.<Integer>actorOf(handler((m, ctx) -> { })).spawn();
        Pid withState = system.statefulActorOf(stateful, 0).withId("mailbox-size-stateful").spawn();
        Pid overridden = system.<Integer>actorOf(handler((m, ctx) -> { }))
                .withMailboxConfig(new ResizableMailboxConfig().setMaxCapacity(7)).spawn();
        assertEquals(100, system.getActor(plain).getCapacity());
        assertEquals(100, system.getActor(withState).getCapacity());
        assertEquals(7, system.getActor(overridden).getCapacity());
    }

    @Test
    void mailboxIsActuallyBoundedToTheConfiguredSize() throws Exception {
        GatedHandler handler = new GatedHandler();
        Pid pid = systemWithMailbox(3).actorOf(handler).spawn();
        pid.tell(0);
        handler.entered.await();
        @SuppressWarnings("unchecked")
        Actor<Integer> actor = (Actor<Integer>) system.getActor(pid);
        IntStream.rangeClosed(1, 3).forEach(i -> assertTrue(actor.offer(i, Duration.ZERO)));
        assertFalse(actor.offer(4, Duration.ZERO));
        handler.gate.countDown();
    }

    // --- idle actors ---

    @Test
    void idleActorDoesNotPoll() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch received = new CountDownLatch(1);
        system = new ActorSystem();
        Pid pid = system.<Integer>actorOf(handler((m, ctx) -> received.countDown()))
                .withMailboxProvider((config, hint) -> new LinkedMailbox<>(10) {
                    @Override public Integer poll() { calls.incrementAndGet(); return super.poll(); }
                    @Override public Integer poll(long t, TimeUnit u) throws InterruptedException {
                        calls.incrementAndGet();
                        return super.poll(t, u);
                    }
                    @Override public Integer take() throws InterruptedException {
                        calls.incrementAndGet();
                        return super.take();
                    }
                }).spawn();
        Thread.sleep(300);
        assertTrue(calls.get() <= 2, "idle actor touched its mailbox " + calls.get() + " times");
        pid.tell(1);
        assertTrue(received.await(1, TimeUnit.SECONDS));
    }

    @Test
    void parkedActorsStopPromptlyOnBothMailboxTypes() throws Exception {
        for (var mailbox : List.of(new LinkedMailbox<Integer>(10), new MpscMailbox<Integer>())) {
            AtomicReference<Thread> loop = new AtomicReference<>();
            CountDownLatch received = new CountDownLatch(1);
            system = new ActorSystem();
            Pid pid = system.<Integer>actorOf(handler((m, ctx) -> {
                loop.set(Thread.currentThread());
                received.countDown();
            })).withMailboxProvider((config, hint) -> mailbox).spawn();
            pid.tell(1);
            received.await();
            system.shutdown();
            assertTrue(loop.get().join(Duration.ofSeconds(1)));
        }
    }

    // --- restarts ---

    @Test
    void restartKeepsMessageOrderEvenWithAFullMailbox() throws Exception {
        List<Integer> received = Collections.synchronizedList(new ArrayList<>());
        Pid pid = systemWithMailbox(5).<Integer>actorOf(handler((m, ctx) -> {
            if (m % 50 == 7) {
                throw new IllegalStateException("boom");
            }
            received.add(m);
        })).withSupervisionStrategy(SupervisionStrategy.RESTART).spawn();
        IntStream.range(0, 500).forEach(pid::tell);
        await(() -> received.size() == 490);
        assertEquals(IntStream.range(0, 500).filter(i -> i % 50 != 7).boxed().toList(), received);
    }

    @Test
    void escalatedRestartLeavesOneMailboxThread() throws Exception {
        system = new ActorSystem();
        Set<Thread> threads = ConcurrentHashMap.newKeySet();
        AtomicInteger count = new AtomicInteger();
        Pid parent = system.<Integer>actorOf(handler((m, ctx) -> { }))
                .withSupervisionStrategy(SupervisionStrategy.RESTART).spawn();
        Pid child = system.<Integer>actorOf(handler((m, ctx) -> {
            threads.add(Thread.currentThread());
            count.incrementAndGet();
            if (m == -1) {
                throw new IllegalStateException("boom");
            }
        })).withParent(system.getActor(parent)).withSupervisionStrategy(SupervisionStrategy.ESCALATE).spawn();
        child.tell(-1);
        await(() -> count.get() == 1);
        await(() -> threads.stream().noneMatch(Thread::isAlive));
        IntStream.range(0, 100).forEach(child::tell);
        await(() -> count.get() == 101);
        assertEquals(2, threads.size());
    }

    @Test
    void idleStatefulActorRestartsAndReprocessesWithoutAnotherMessage() throws Exception {
        system = new ActorSystem();
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch reprocessed = new CountDownLatch(1);
        StatefulHandler<Integer, Integer> handler = new StatefulHandler<>() {
            @Override public Integer receive(Integer m, Integer state, ActorContext ctx) {
                if (attempts.incrementAndGet() == 1) {
                    // Let the mailbox loop park before the failure is reported
                    try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    throw new IllegalStateException("boom");
                }
                reprocessed.countDown();
                return state;
            }
            @Override public Integer preStart(Integer state, ActorContext ctx) {
                starts.incrementAndGet();
                return state;
            }
            @Override public boolean onError(Integer m, Integer state, Throwable e, ActorContext ctx) {
                return true;
            }
        };
        Pid pid = system.statefulActorOf(handler, 0).withId("restart-idle-" + System.nanoTime())
                .withRetryStrategy(new com.cajunsystems.persistence.RetryStrategy(0, 1, 1, 1, e -> false))
                .withSupervisionStrategy(SupervisionStrategy.RESTART).spawn();
        pid.tell(1);
        assertTrue(reprocessed.await(5, TimeUnit.SECONDS), "failed message was not reprocessed");
        assertEquals(2, starts.get());
    }

    @Test
    void stoppingAnActorWhoseHandlerIsInterruptedDoesNotRestartIt() throws Exception {
        system = new ActorSystem();
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger starts = new AtomicInteger();
        Pid parent = system.<Integer>actorOf(handler((m, ctx) -> { }))
                .withSupervisionStrategy(SupervisionStrategy.RESTART).spawn();
        Pid child = system.<Integer>actorOf(new Handler<Integer>() {
            @Override public void receive(Integer m, ActorContext ctx) {
                entered.countDown();
                try {
                    Thread.sleep(20_000);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            @Override public void preStart(ActorContext ctx) {
                starts.incrementAndGet();
            }
        }).withParent(system.getActor(parent)).withSupervisionStrategy(SupervisionStrategy.ESCALATE).spawn();
        Actor<?> actor = system.getActor(child);
        child.tell(0);
        entered.await();
        system.stopActor(child);
        assertFalse(actor.isRunning());
        assertEquals(1, starts.get());
    }

    // --- loggers ---

    @Test
    void spawningActorsDoesNotRegisterLoggers() {
        system = new ActorSystem();
        Handler<Integer> handler = handler((m, ctx) -> { });
        system.actorOf(handler).spawn();
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        int before = context.getLoggerList().size();
        for (int i = 0; i < 50; i++) {
            system.actorOf(handler).spawn();
        }
        assertEquals(before, context.getLoggerList().size());
    }

    @Test
    void actorLoggerPrefixesTheActorIdAndKeepsTheCallSite() {
        var classLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(MailboxDeliveryTest.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                event.getCallerData(); // computed lazily from the current stack
                super.append(event);
            }
        };
        appender.start();
        classLogger.addAppender(appender);
        try {
            Exception cause = new Exception("x");
            new ActorLogger(MailboxDeliveryTest.class, "user{}:1").error("got {} and {}", 1, 2, cause);
            ILoggingEvent event = appender.list.get(0);
            assertEquals("[user{}:1] got 1 and 2", event.getFormattedMessage());
            assertEquals("x", event.getThrowableProxy().getMessage());
            assertEquals("actorLoggerPrefixesTheActorIdAndKeepsTheCallSite",
                    event.getCallerData()[0].getMethodName());
        } finally {
            classLogger.detachAppender(appender);
        }
    }
}

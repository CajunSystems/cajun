package com.cajunsystems;

import com.cajunsystems.mailbox.Mailbox;
import com.cajunsystems.config.ThreadPoolFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Encapsulates mailbox polling and message dispatch for an actor.
 * Handles batching, interruption, and exception routing.
 *
 * @param <T> The type of messages in the mailbox
 */
public class MailboxProcessor<T> {
    private static final Logger logger = LoggerFactory.getLogger(Actor.class);

    /** How long a sender waits for space in a full mailbox before {@link #tell} throws. */
    static final long DEFAULT_SEND_TIMEOUT_MS = 30_000;

    /** How often a sender waiting for space re-checks whether the actor has been stopped. */
    private static final long SEND_WAIT_SLICE_MS = 100;

    private final String actorId;
    private final Mailbox<T> mailbox;
    private final int batchSize;
    private final BiConsumer<T, Throwable> exceptionHandler;
    private final ActorLifecycle<T> lifecycle;
    private final ThreadPoolFactory threadPoolFactory;

    private volatile boolean running = false;
    private volatile boolean restartRequested = false;
    // Set by a full stop(), cleared by start(); releases senders waiting for space
    private volatile boolean stopped = false;
    // The thread that owns the mailbox loop. A loop that finds it is no longer the owner exits,
    // so an actor stopped and restarted from inside its own handler never has two loops.
    private volatile Thread thread;
    // The thread running preStart(), before the loop thread exists
    private volatile Thread startingThread;

    // Messages taken from the mailbox but not yet processed; survives a restart. Touched only by the
    // owning thread, and handed to the next owner by Thread.start().
    private volatile ArrayDeque<T> batch;

    // Messages from senders that must not wait (see enterNonBlockingSends), sent while the mailbox
    // was full. The loop moves them to the mailbox, in order, as space appears.
    private final LinkedBlockingQueue<T> overflow = new LinkedBlockingQueue<>();
    private volatile boolean overflowReported = false;

    // Set while another thread stops this actor
    private volatile boolean stoppedByOther = false;

    // Lets other threads wake a loop that is parked on an empty mailbox. The lock ensures that the
    // interrupt used for this can never reach a message handler.
    private final Object parkLock = new Object();
    private Thread parkedThread;
    private boolean woken;

    // True on threads that must never wait for space in a mailbox
    private static final ThreadLocal<Boolean> nonBlockingSends = new ThreadLocal<>();

    private long sendTimeoutMs = DEFAULT_SEND_TIMEOUT_MS;
    private volatile CountDownLatch readyLatch;
    private Runnable restartCallback;

    /**
     * Creates a new mailbox processor.
     *
     * @param actorId          The ID of the actor for logging
     * @param mailbox          The mailbox to poll messages from
     * @param batchSize        Number of messages to process per batch
     * @param exceptionHandler Handler to route message processing errors
     * @param lifecycle        Lifecycle hooks (preStart/postStop)
     */
    public MailboxProcessor(
            String actorId,
            Mailbox<T> mailbox,
            int batchSize,
            BiConsumer<T, Throwable> exceptionHandler,
            ActorLifecycle<T> lifecycle) {
        this(actorId, mailbox, batchSize, exceptionHandler, lifecycle, null);
    }

    /**
     * Creates a new mailbox processor with a thread pool factory.
     *
     * @param actorId          The ID of the actor for logging
     * @param mailbox          The mailbox to poll messages from
     * @param batchSize        Number of messages to process per batch
     * @param exceptionHandler Handler to route message processing errors
     * @param lifecycle        Lifecycle hooks (preStart/postStop)
     * @param threadPoolFactory The thread pool factory, or null to use default virtual threads
     */
    public MailboxProcessor(
            String actorId,
            Mailbox<T> mailbox,
            int batchSize,
            BiConsumer<T, Throwable> exceptionHandler,
            ActorLifecycle<T> lifecycle,
            ThreadPoolFactory threadPoolFactory) {
        this.actorId = actorId;
        this.mailbox = mailbox;
        this.batchSize = batchSize;
        this.batch = new ArrayDeque<>(batchSize);
        this.exceptionHandler = exceptionHandler;
        this.lifecycle = lifecycle;
        this.threadPoolFactory = threadPoolFactory;
        this.restartCallback = null;
    }

    /**
     * Starts mailbox polling using the configured thread factory or virtual threads.
     * Blocks until the actor thread is actually running to avoid race conditions with the ask pattern.
     */
    public void start() {
        if (running) {
            logger.debug("Actor {} mailbox already running", actorId);
            return;
        }
        running = true;
        stopped = false;
        stoppedByOther = false;
        logger.info("Starting actor {} mailbox", actorId);
        startingThread = Thread.currentThread();
        try {
            lifecycle.preStart();
        } finally {
            startingThread = null;
        }

        // Create a latch to signal when the actor thread is actually running
        readyLatch = new CountDownLatch(1);

        // Use the configured thread pool factory, or fall back to virtual threads (default behavior)
        Thread loopThread = threadPoolFactory != null
                ? threadPoolFactory.createThreadFactory(actorId).newThread(this::processMailboxLoop)
                : Thread.ofVirtual().name("actor-" + actorId).unstarted(this::processMailboxLoop);
        // Publish the owner before the loop runs: the loop checks it on every iteration
        thread = loopThread;
        loopThread.start();

        // Wait for the actor thread to signal it's ready (with a timeout to avoid hanging)
        try {
            if (!readyLatch.await(5, TimeUnit.SECONDS)) {
                logger.warn("Actor {} did not start within timeout", actorId);
            }
        } catch (InterruptedException e) {
            logger.warn("Interrupted while waiting for actor {} to start", actorId);
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stops mailbox polling and drains remaining messages.
     */
    public void stop() {
        stop(true);
    }

    /**
     * Stops mailbox polling with optional mailbox clearing.
     *
     * @param clearMailbox If true, clears pending messages; if false, preserves them (for restart)
     */
    public void stop(boolean clearMailbox) {
        if (!running) {
            return;
        }
        running = false;
        logger.debug("Stopping actor {} mailbox (clearMailbox={})", actorId, clearMailbox);
        if (clearMailbox) {
            stopped = true;
            mailbox.clear();
        }
        // Only interrupt and join if we're NOT on the mailbox thread itself
        // (during restart, we're called from within the mailbox thread)
        Thread loopThread = thread;
        boolean onLoopThread = Thread.currentThread() == loopThread;
        if (loopThread != null && !onLoopThread) {
            stoppedByOther = true;
            loopThread.interrupt();
            try {
                loopThread.join(TimeUnit.SECONDS.toMillis(1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (clearMailbox) {
            overflow.clear();
            if (!onLoopThread) {
                // Replaced, not cleared: a handler that outlived the join may still use the old one
                batch = new ArrayDeque<>(batchSize);
            }
            // else: the actor is stopping itself. If a supervisor restarts it, the messages it had
            // already taken from the mailbox are still processed.
        }
        thread = null;
        lifecycle.postStop();
    }

    /**
     * Marks the current thread as one that must never wait for space in a mailbox: messages it
     * sends to a full mailbox are queued beyond the mailbox's limit instead.
     * <p>
     * Used on every thread that runs actor code, because actors waiting for each other (or for
     * themselves) could deadlock, and on shared timer and journal threads, because one full mailbox
     * would hold up unrelated actors.
     *
     * @return the previous setting, to be passed to {@link #exitNonBlockingSends}
     */
    static boolean enterNonBlockingSends() {
        boolean previous = nonBlockingSends.get() != null;
        nonBlockingSends.set(Boolean.TRUE);
        return previous;
    }

    static void exitNonBlockingSends(boolean previous) {
        if (!previous) {
            nonBlockingSends.remove();
        }
    }

    /**
     * Delivers a message to the mailbox.
     * <p>
     * If the mailbox is full:
     * <ul>
     *   <li>A sender outside the actor system waits until the actor makes room. If there is still
     *       no room after 30 seconds, or the sender is interrupted, this method throws. If the
     *       actor is stopped meanwhile, the message is dropped with a warning, like any message to
     *       an actor that no longer exists.</li>
     *   <li>A message sent by an actor, or by a timer, never waits. It is queued beyond the
     *       mailbox's limit, behind the messages already there.</li>
     * </ul>
     *
     * @param message The message to enqueue
     * @throws MailboxFullException if the message could not be enqueued
     */
    public void tell(T message) {
        tell(message, sendTimeoutMs);
    }

    /**
     * As {@link #tell(Object)}, with a limit on how long to wait for space.
     */
    void tell(T message, long timeoutMs) {
        if (nonBlockingSends.get() != null || Thread.currentThread() == startingThread) {
            // Queue behind earlier overflow, so that messages from one sender stay in order
            if (!overflow.isEmpty() || !mailbox.offer(message)) {
                addToOverflow(message);
            }
            return;
        }
        long waitMs = Math.min(timeoutMs, sendTimeoutMs);
        try {
            if (!offer(message, TimeUnit.MILLISECONDS.toNanos(waitMs))) {
                if (stopped) {
                    logger.warn("Dropped message to actor {}: actor stopped while its mailbox was full", actorId);
                    return;
                }
                throw sendFailed("no space after " + waitMs + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw sendFailed("the sender was interrupted while waiting for space");
        }
    }

    private void addToOverflow(T message) {
        overflow.add(message);
        if (!overflowReported) {
            overflowReported = true;
            logger.warn("Actor {} mailbox is full; queueing messages from other actors beyond its limit", actorId);
        }
        // The loop may have emptied the mailbox and parked since we found it full
        wakeLoop();
    }

    /**
     * Delivers a message only if the mailbox has room for it now.
     *
     * @return true if the message was enqueued, false if the mailbox is full
     */
    boolean offer(T message) {
        return mailbox.offer(message);
    }

    /**
     * Delivers a message, waiting at most the given time for space.
     *
     * @return true if the message was enqueued, false if there was no space or the actor stopped
     */
    boolean offer(T message, long timeoutNanos) throws InterruptedException {
        if (mailbox.offer(message)) {
            return true;
        }
        if (Thread.currentThread() == thread || Thread.currentThread() == startingThread) {
            return false; // Only this thread could make room
        }
        long deadline = System.nanoTime() + timeoutNanos;
        long remaining;
        while (!stopped && (remaining = deadline - System.nanoTime()) > 0) {
            long slice = Math.min(TimeUnit.MILLISECONDS.toNanos(SEND_WAIT_SLICE_MS), remaining);
            long started = System.nanoTime();
            if (mailbox.offer(message, slice, TimeUnit.NANOSECONDS)) {
                return true;
            }
            if (System.nanoTime() - started < slice / 2) {
                // This mailbox rejects without waiting; do not spin on it
                Thread.sleep(1);
            }
        }
        return false;
    }

    private MailboxFullException sendFailed(String reason) {
        MailboxFullException e = new MailboxFullException(actorId, reason);
        // Logged as well as thrown: some callers (e.g. scheduled sends) have nobody to throw to
        logger.error(e.getMessage());
        return e;
    }

    /** Overrides how long senders wait for space; for tests. */
    void setSendTimeoutMs(long sendTimeoutMs) {
        this.sendTimeoutMs = sendTimeoutMs;
    }

    /**
     * Whether another thread stopped this mailbox while the calling thread, which runs its loop, was
     * handling a message. False if the handler stopped the actor itself.
     */
    boolean isLoopStoppedByOther() {
        return stoppedByOther || (thread != null && Thread.currentThread() != thread);
    }

    /**
     * Returns true if the mailbox processor is running.
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Gets the current number of messages in the mailbox.
     */
    public int getCurrentSize() {
        return mailbox.size() + overflow.size();
    }

    /**
     * Gets the remaining capacity of the mailbox.
     */
    public int getRemainingCapacity() {
        return mailbox.remainingCapacity();
    }

    /**
     * Requests a restart of the actor. The restart will happen after the current batch completes.
     * May be called from any thread; an idle actor is woken to restart at once.
     *
     * @param callback The callback to execute for the restart (typically stop + start)
     */
    public void requestRestart(Runnable callback) {
        this.restartCallback = callback;
        this.restartRequested = true;
        wakeLoop();
    }

    /**
     * Makes a parked loop check for work other than mailbox messages. Does nothing if the loop is
     * not parked, since it checks before parking. Publish the work before calling this.
     */
    private void wakeLoop() {
        synchronized (parkLock) {
            if (parkedThread != null && !woken) {
                woken = true;
                parkedThread.interrupt();
            }
        }
    }

    /**
     * Waits for the next message.
     *
     * @return the message, or null if there may be other work to do
     * @throws InterruptedException if the actor is being stopped
     */
    private T park() throws InterruptedException {
        synchronized (parkLock) {
            parkedThread = Thread.currentThread();
            woken = false;
        }
        try {
            if (restartRequested || !overflow.isEmpty() || !isLoopActive()) {
                return null;
            }
            return mailbox.take();
        } catch (InterruptedException e) {
            synchronized (parkLock) {
                if (woken) {
                    return null;
                }
            }
            throw e;
        } finally {
            synchronized (parkLock) {
                // A newer loop may already have taken over
                if (parkedThread == Thread.currentThread()) {
                    parkedThread = null;
                    if (woken) {
                        // Clear our own interrupt. One from stop() may go with it, but stop()
                        // clears `running` first, which ends the loop anyway.
                        woken = false;
                        Thread.interrupted();
                    }
                }
            }
        }
    }

    /**
     * Drops the oldest message from the mailbox to make room when using DROP_OLDEST strategy.
     *
     * @return true if a message was dropped, false otherwise
     */
    public boolean dropOldestMessage() {
        if (mailbox.isEmpty()) {
            return false;
        }
        try {
            T removed = mailbox.poll();
            if (removed != null) {
                logger.debug("Actor {} dropped oldest message to make room", actorId);
                return true;
            }
        } catch (Exception e) {
            logger.error("Error dropping oldest message in actor {}: {}", actorId, e.getMessage(), e);
        }
        return false;
    }

    private void processMailboxLoop() {
        // Signal that the thread is now running and ready to process messages
        if (readyLatch != null) {
            readyLatch.countDown();
        }
        // This thread runs nothing but actor code
        enterNonBlockingSends();

        boolean shouldRestart = false;
        Runnable pendingRestart = null;

        while (isLoopActive()) {
            // Check if restart was requested before starting a new batch
            if (restartRequested) {
                shouldRestart = true;
                pendingRestart = restartCallback;
                restartRequested = false;
                restartCallback = null;
                running = false;
                break;
            }

            try {
                if (batch.isEmpty()) {
                    moveOverflowToMailbox();
                    T first = mailbox.poll();
                    if (first == null) {
                        first = park();
                    }
                    if (first == null) {
                        continue;
                    }
                    batch.add(first);
                    if (batchSize > 1) {
                        mailbox.drainTo(batch, batchSize - 1);
                    }
                    moveOverflowToMailbox();
                }
                // Each message leaves the batch before it is handled. Whatever is left when the
                // loop ends early is picked up, in order, by the loop of the restarted actor.
                while (isLoopActive() && !restartRequested && !batch.isEmpty()) {
                    T msg = batch.poll();
                    try {
                        lifecycle.receive(msg);
                    } catch (Throwable e) {
                        if (stoppedByOther) {
                            // Most likely our interrupt. Supervision could restart the actor while
                            // stop() is still running.
                            logger.debug("Actor {} handler failed while being stopped", actorId, e);
                            break;
                        }
                        logger.error("Actor {} error processing message: {}", actorId, msg, e);
                        // The Supervisor handles reprocessing via its shouldReprocess flag
                        exceptionHandler.accept(msg, e);
                    } finally {
                        // An interrupt left behind by a handler would end the loop. stop() clears
                        // `running` before it interrupts, so its interrupt is never discarded.
                        if (Thread.interrupted() && !isLoopActive()) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            } catch (InterruptedException e) {
                logger.debug("Actor {} mailbox interrupted", actorId);
                Thread.currentThread().interrupt();
                break;
            }
        }

        // Execute restart after loop exits cleanly
        if (shouldRestart && pendingRestart != null) {
            pendingRestart.run();
        }
    }

    private boolean isLoopActive() {
        return running && Thread.currentThread() == thread;
    }

    private void moveOverflowToMailbox() {
        // Removed only after it is in the mailbox, so a sender never sees an empty overflow while
        // its previous message is in neither
        T next;
        while ((next = overflow.peek()) != null && mailbox.offer(next)) {
            overflow.poll();
        }
    }
}

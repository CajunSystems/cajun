package com.cajunsystems;

import com.cajunsystems.mailbox.Mailbox;
import com.cajunsystems.config.ThreadPoolFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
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

    // Both deques are touched only by the owning (or starting) thread, and are handed to the next
    // owner by Thread.start().
    // Messages taken from the mailbox but not yet processed; survives a restart.
    private volatile ArrayDeque<T> batch;
    // Messages the actor sent to itself while its mailbox was full. The actor cannot wait for
    // space that only it can free, so they are kept here until they fit in the mailbox.
    private volatile ArrayDeque<T> selfOverflow = new ArrayDeque<>(0);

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
            loopThread.interrupt();
            try {
                loopThread.join(TimeUnit.SECONDS.toMillis(1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (clearMailbox) {
            // Replaced, not cleared: a handler that outlived the join may still be using the old one
            selfOverflow = new ArrayDeque<>(0);
            if (!onLoopThread) {
                batch = new ArrayDeque<>(batchSize);
            }
            // else: the actor is stopping itself. If a supervisor restarts it, the messages it had
            // already taken from the mailbox are still processed.
        }
        thread = null;
        lifecycle.postStop();
    }

    /**
     * Delivers a message to the mailbox, waiting for space if it is full.
     * <p>
     * A message is never discarded without the sender or the log saying so:
     * <ul>
     *   <li>If the mailbox is full, the caller waits until the actor makes room. If there is still
     *       no room after 30 seconds, or the caller is interrupted, this method throws.</li>
     *   <li>A message an actor sends to itself never waits, because only that actor can make
     *       room. It is queued behind the messages already in the mailbox.</li>
     *   <li>If the actor is stopped while the caller waits, the message is dropped with a warning,
     *       like any message to an actor that no longer exists.</li>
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
        if (isActorThread()) {
            // Keep the actor's messages to itself in order: queue behind any that are waiting
            if (!selfOverflow.isEmpty() || !mailbox.offer(message)) {
                selfOverflow.add(message);
            }
            return;
        }
        if (!mailbox.offer(message)) {
            waitForSpace(message, Math.min(timeoutMs, sendTimeoutMs));
        }
    }

    /**
     * Delivers a message only if the mailbox has room for it now.
     *
     * @return true if the message was enqueued, false if the mailbox is full
     */
    boolean offer(T message) {
        return mailbox.offer(message);
    }

    private void waitForSpace(T message, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            do {
                if (stopped) {
                    logger.warn("Dropped message to actor {}: actor stopped while its mailbox was full", actorId);
                    return;
                }
                if (mailbox.offer(message, Math.min(SEND_WAIT_SLICE_MS, timeoutMs), TimeUnit.MILLISECONDS)) {
                    return;
                }
            } while (System.nanoTime() - deadline < 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw sendFailed("the sender was interrupted while waiting for space");
        }
        throw sendFailed("no space after " + timeoutMs + " ms");
    }

    private MailboxFullException sendFailed(String reason) {
        MailboxFullException e = new MailboxFullException(actorId, reason);
        // Logged as well as thrown: some callers (e.g. scheduled sends) have nobody to throw to
        logger.error(e.getMessage());
        return e;
    }

    /**
     * Returns true if the caller is the thread that drains (or is about to start) this mailbox.
     */
    private boolean isActorThread() {
        Thread current = Thread.currentThread();
        return current == thread || current == startingThread;
    }

    /** Overrides how long senders wait for space; for tests. */
    void setSendTimeoutMs(long sendTimeoutMs) {
        this.sendTimeoutMs = sendTimeoutMs;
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
        return mailbox.size() + selfOverflow.size();
    }

    /**
     * Gets the remaining capacity of the mailbox.
     */
    public int getRemainingCapacity() {
        return mailbox.remainingCapacity();
    }

    /**
     * Requests a restart of the actor. The restart will happen after the current batch completes.
     * Must be called from the actor's own thread (i.e. while it handles a message): an idle actor
     * is parked on its mailbox and would not notice the request until its next message.
     *
     * @param callback The callback to execute for the restart (typically stop + start)
     */
    public void requestRestart(Runnable callback) {
        this.restartCallback = callback;
        this.restartRequested = true;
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
                    moveSelfOverflowToMailbox();
                    // Park until a message arrives; stop() interrupts. Never park while
                    // self-sent messages are still waiting to be moved.
                    T first = selfOverflow.isEmpty() ? mailbox.take() : mailbox.poll();
                    if (first == null) {
                        continue;
                    }
                    batch.add(first);
                    if (batchSize > 1) {
                        mailbox.drainTo(batch, batchSize - 1);
                    }
                    moveSelfOverflowToMailbox();
                }
                // Each message leaves the batch before it is handled. Whatever is left when the
                // loop ends early is picked up, in order, by the loop of the restarted actor.
                while (isLoopActive() && !restartRequested && !batch.isEmpty()) {
                    T msg = batch.poll();
                    try {
                        lifecycle.receive(msg);
                    } catch (Throwable e) {
                        logger.error("Actor {} error processing message: {}", actorId, msg, e);
                        // The Supervisor handles reprocessing via its shouldReprocess flag
                        exceptionHandler.accept(msg, e);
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

    private void moveSelfOverflowToMailbox() {
        ArrayDeque<T> overflow = selfOverflow;
        while (!overflow.isEmpty() && mailbox.offer(overflow.peek())) {
            overflow.poll();
        }
    }
}

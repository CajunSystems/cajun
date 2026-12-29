# Changelog

All notable changes to the Cajun actor system will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed

- **Stateful actors handled several messages at once and lost state updates** (#39). They now
  journal and handle one message at a time, in the order received, on the actor's own thread.
  - A message that is being retried holds up the ones behind it.
  - Each message is written to the journal at once instead of waiting for a batch to fill, so an idle
    actor responds without the batch delay (100 ms by default). A busy actor has a lower peak rate
    than before, about a third with a file journal and less with a faster asynchronous one.
  - Waiting messages now stay in the mailbox, so its limit and backpressure apply to stateful
    actors. They are journaled when their turn comes, not when they arrive; stopping the actor
    discards them, as for other actors.
  - Stopping an actor interrupts a handler that is running, as for other actors.
  - Stopping an actor waits up to 10 seconds for snapshots that are still being saved, then up to 10
    more for the final one.
  - Messages sent from a handler now carry the actor as their sender.
- **One failure could stop a stateful actor or change its state twice.** An `Error` in a retry, a
  retry predicate that throws and an `Error` while writing the journal are now reported like other
  failures. A snapshot store that throws no longer causes the message to be applied again.
- **An interrupt flag left set by a handler ended the actor's loop** while it still reported that it
  was running.
- **Snapshots could delete journal entries they did not contain** in sync truncation mode, if more
  messages were handled while the snapshot was being saved, or if saving it failed.
- **`tell` silently dropped messages once a mailbox was full** (10,000 waiting by default). A
  sender outside the actor system now waits for space. After 30 seconds without space, or if
  interrupted, `tell` throws the new `MailboxFullException`; `ask` waits no longer than its own
  timeout. Messages sent by actors and delayed messages never wait: they are queued beyond the
  mailbox's limit, so actors cannot deadlock on each other. Actors configured with `DROP_NEW` or
  `DROP_OLDEST` still drop.
- **`tellWithOptions` returned `true` for messages dropped by a full mailbox.** It now returns
  `false`, within the timeout given in its options.
- **`BackpressureConfig.setStrategy` was ignored** when passed at spawn; every actor used `BLOCK`.
  Custom handlers in the config were ignored too. `configureBackpressure` now changes only the
  settings it is given, instead of resetting the others to their defaults.
- **Backpressure thresholds were ignored.** The warning, critical and recovery thresholds had no
  effect; only the high and low watermarks did. All now apply. The critical threshold and the high
  watermark are one setting, as are the recovery threshold and the low watermark: the last value set
  wins, and the defaults remain 0.8 and 0.2.
- **`MpscMailbox` could lose or duplicate messages** when a sender dropped the oldest message, or
  the actor was stopped, while the actor was reading.
- **The actor system's `MailboxConfig` was ignored** by `actorOf`/`statefulActorOf`, and sizes
  below 10,000 were raised to 10,000 for `IO_BOUND` (default) actors. `CPU_BOUND` actors use
  `MpscMailbox`, which remains unbounded.
- **`MpscMailbox` did not wake a waiting actor**, adding about 1 ms per message. `lib` carried an
  outdated copy of the class that shadowed the one in `cajun-mailbox`; the copy is removed.
- **Idle actors polled their mailbox every millisecond.** They now park until a message arrives.
  Custom `Mailbox` implementations must have a working, interruptible `take()`.
- **Each actor registered a logger that was never released**, slowing every later spawn. Actors now
  log to their class's logger with an `[actorId]` prefix; the logger name no longer contains the
  actor ID.
- **An `ESCALATE` → parent-`RESTART` left two threads processing one mailbox**, and a self-`RESTART`
  could reorder messages or deadlock on a full mailbox.
- **LMDB journals could not be read back, and entries were overwritten** (#41). Sequence numbers got
  stuck at 10, or started again from 0 when actors shared a store, so recovery ignored the journal.
  Snapshots after sequence 9 could also be passed over for an older one.
  - LMDB records now use a new key format. After upgrading, an actor's most recent old snapshot is
    still used. Its old journal entries are not replayed, because some may have been overwritten.
  - Older versions cannot read records written by this one.
  - Journals now keep every entry until you delete it, because automatic truncation does not cover
    LMDB. Call `truncateBefore` with the latest snapshot's sequence number from time to time, or the
    map eventually fills up and new messages fail. See the persistence guide.

## [0.7.2] - 2026-07-25

### Fixed

- **Supervision: `ESCALATE` → parent-`RESTART` left a stateful child dead.** A stateful
  child spawned with `ESCALATE`, whose parent used `RESTART`, was restarted but never
  processed another message (every `ask` timed out). Root cause: `Actor.stop()` — run on the
  `ESCALATE` path — calls `ActorSystem.shutdown(actorId)`, which removes the actor from the
  system registry; the parent's `RESTART` branch then revived it with a raw `start()` that
  never re-registered it, so message routing silently dropped everything sent to the restarted
  child. The `Supervisor` now re-registers the child with the system on a supervised
  `RESTART`/`RESUME`, and does so **before** restarting the mailbox so no message is dropped in
  the startup window (a message arriving then is buffered in the mailbox and processed once the
  loop runs).

- **Stateful persistence executor not re-created after a full-stop restart.** A full `stop()`
  shuts down `StatefulActor`'s persistence executor; `preStart()` now re-creates it on restart
  if it was shut down, so state initialization, retries, and async truncation keep working after
  an `ESCALATE`/parent-driven restart. The lightweight self-`RESTART` path keeps its live
  executor (no leak).

- **`PersistenceFactory.create*(String baseDir)` ignored its `baseDir` argument.** Every store
  silently shared the single global `cajun_persistence` directory keyed only by actor id,
  breaking per-run/per-test isolation. The `baseDir` now roots a `FileSystemPersistenceProvider`
  at that directory; a `cajun.persistence.dir` system property is consulted as a fallback when no
  argument is given.

- **`spawnAndAwaitReady` leaked an actor on failure.** When readiness timed out or the waiting
  thread was interrupted, the method threw without stopping the started actor, whose PID the
  caller never received. It now stops the actor before throwing.

### Added

- **Supervisor observability.** `Handler` and `StatefulHandler` gain default `onChildFailed(Pid,
  Throwable, ActorContext)` and `onChildRestarted(Pid, ActorContext)` callbacks so a parent can
  observe child failures/restarts (metrics, alerting, circuit-breaking), not just configure a
  strategy. Invoked on the supervising thread — implementations must be thread-safe (documented
  on the interfaces).

- **`StatefulActorBuilder` ergonomics.** `withParent(Pid)`, `withRetryStrategy(RetryStrategy)`,
  `withErrorHook(Consumer<Throwable>)`, and `spawnAndAwaitReady(Duration)` — configure persistence
  retry/error handling and await cold-start readiness declaratively at spawn time instead of via a
  post-spawn cast that races with async init.

- **`TestActorContext`** (`com.cajunsystems.testkit`): a dependency-free `ActorContext` test double
  that records `tell`/`tellSelf`/`reply`/`forward` and lets tests pre-seed the sender/parent, so
  handlers can be unit-tested without an `ActorSystem`.

### Changed

- **Documented the `preStart`/`postStop` lifecycle contract across restart paths** on
  `Actor.stopForRestart`: self-`RESTART` fires only `preStart`; `ESCALATE`/full-stop fires
  `postStop` then `preStart`. Re-arming work belongs in `preStart` (which fires on every restart
  path).

- **`IdStrategy` no longer uses string templates (`STR."..."`)** — a Java 21 preview feature that
  was later removed — replaced with plain string concatenation, so Cajun's own sources no longer
  depend on a preview feature. (Note: `--enable-preview` is still required at build/runtime because
  the transitive `com.cajunsystems:roux:0.2.1` dependency is itself preview-compiled.)

- The `lib` test JVM now runs in a UTF-8 locale so actor ids containing non-ASCII/emoji characters
  work with file-path-based persistence regardless of the host OS locale.

---

## [0.7.0] - 2026-04-01

### Added

- **Roux Effect System integration** (Milestones 1–3): Replaced Cajun's bespoke
  `Effect<State,Error,Result>` monad with Roux (`com.cajunsystems:roux:0.2.1`),
  a production-quality functional effect system for Java 21+.

- **`ActorEffectRuntime`**: Roux `EffectRuntime` backed by the actor system's executor —
  effects dispatched through actor threads, not a separate virtual-thread pool.

- **`EffectActorBuilder`** and **`ActorSystemEffectExtensions`**: Fluent API for spawning actors
  that handle messages as `Effect<E, A>` pipelines.

- **`LogCapability`** and **`ConsoleLogHandler`**: Roux-native `Capability<R>` / `CapabilityHandler`
  for structured logging inside effects.

- **11 runnable effect actor examples** covering: error handling, retry policies, timeout,
  stateful composition (ask pattern), multi-stage pipelines, fan-out dispatchers, custom
  capabilities, parallel execution (`parAll`, `race`, `traverse`), and resource management
  (`Resource<A>`).

- **`docs/effect-actors/`**: Four guides — Getting Started, Patterns Catalogue, Capabilities,
  and Migration (v0.1.0 → v0.2.1).

### Changed

- Roux dependency upgraded from `0.1.0` → `0.2.1`. New APIs available:
  `retry(n)`, `retryWithDelay()`, `retry(RetryPolicy)`, `timeout(Duration)`,
  `tap()`, `tapError()`, `Effects.parAll/race/traverse`, `Resource<A>`,
  `Effect.unit/runnable/sleep/when/unless`.

- **`ActorEffectRuntime.close()`** is now a no-op — the executor lifecycle is owned by
  `ActorSystem`, not the runtime. Fixes double-shutdown on `AutoCloseable` scope exit.

- All capability handlers migrated to `CapabilityHandler.builder()` pattern, which
  auto-throws `UnsupportedOperationException` for unregistered capability types.

### Removed

- **Old `functional/` effect system** (hard cut, no deprecated wrappers):
  `Effect<State,Error,Result>`, `ThrowableEffect`, `EffectMatchBuilder`,
  `EffectConversions`, `EffectGenerator`, `GeneratorContext`, `Trampoline`,
  `functional/capabilities/Capability.java`, `functional/capabilities/CapabilityHandler.java`.

---

## [0.4.0] - 2025-12-03

### Added
- **Flexible Actor ID Management System**: Comprehensive ID control with multiple strategies and priority system
  - **4-Tier Priority System**: Explicit IDs → Templates → Strategies → System Default (UUID)
  - **Explicit IDs**: Manually specify exact IDs with `withId("my-actor")`
    - Support for Unicode characters and special symbols
    - Best for singletons and well-known services
  - **ID Templates**: Dynamic ID generation using placeholders with `withIdTemplate("pattern")`
    - **8 Placeholders**: `{seq}`, `{template-seq}`, `{uuid}`, `{short-uuid}`, `{timestamp}`, `{nano}`, `{class}`, `{parent}`
    - Auto-incrementing counters per template prefix
    - Flexible composition: `"user-{seq}"`, `"{class}-{seq}-{short-uuid}"`, `"session-{timestamp}-{seq}"`
  - **Predefined ID Strategies**: Consistent ID generation with `withIdStrategy(IdStrategy.*)`
    - `UUID`: Random UUID (default fallback)
    - `CLASS_BASED_UUID`: `{class}:{uuid}` format
    - `CLASS_BASED_SEQUENTIAL`: `{class}:{seq}` format (most readable)
    - `SEQUENTIAL`: Simple counter
  - **Hierarchical IDs**: Automatic parent/child ID prefixing
    - Children automatically prefixed with parent ID: `"parent/child"`
    - Works with all ID methods (explicit, templates, strategies)
    - Supports deep hierarchies: `"grandparent/parent/child"`
  - **Builder Pattern Integration**: Seamless integration with `ActorBuilder` and `StatefulActorBuilder`
  - **Documentation**: Complete guide with examples, best practices, and use cases

- **Effect Monad for Functional Actors**: Complete functional programming API for actor behaviors
  - **Stack-Safe**: Unbounded effect composition without stack overflow (chain thousands of operations)
  - **Type-Safe Error Handling**: `Effect<State, Error, Result>` with explicit error channel
  - **Composable Operations**: `map`, `flatMap`, `andThen`, `filter`, `recover`, `zip`, `parZip`
  - **Request-Response Pattern**: `Effect.ask(pid, message, timeout)` for actor communication
  - **Checked Exception Support**: `Effect.attempt(() -> ...)` with `ThrowingSupplier` interface
  - **Pattern Matching**: `Effect.match()` with type-safe message routing at match level
  - **Parallel Execution**: `parSequence`, `parZip`, `parTraverse`, `race`, `withTimeout` for concurrent operations
    - **Structured Concurrency**: Uses Java 21's `StructuredTaskScope` for parallel operations
    - **Fail-Fast**: `ShutdownOnFailure` cancels remaining tasks on first error
    - **Race Conditions**: `ShutdownOnSuccess` for first-to-complete semantics
    - **Automatic Cleanup**: Structured scopes ensure proper resource management
  - **Interruption-Based Cancellation**: Virtual thread-native cancellation support
    - **`onInterrupt(Effect)`**: Register cleanup effects for graceful cancellation
    - **`onInterrupt(Runnable)`**: Simple action-based interrupt handling
    - **`checkInterrupted()`**: Check for interruption in long-running computations
    - **Zombie Prevention**: Ensures resources are cleaned up when actors are stopped
    - **Thread.interrupt() Integration**: Preserves interruption status for virtual threads
    - **Example**: `Effect.attempt(() -> db.query()).onInterrupt(() -> db.rollback())`
  - **Conditional Logic**: `Effect.when(predicate, effect, fallback)` for conditional execution
  - **Resource Management**: `bracket` for safe acquire/use/release patterns
  - **Retry Logic**: `retry(maxAttempts, initialDelay)` with exponential backoff
  - **Lazy Evaluation**: `suspend` for deferred computations
  - **Time Control**: `delay(duration)` for suspending execution
  - **Future Integration**: `fromFuture` for CompletableFuture interop
  - **Guaranteed Cleanup**: `ensure` for finalizers that always run
  - **Virtual Thread Optimized**: Natural blocking code without CompletableFuture complexity
  - **Factory Methods**: `of`, `pure`, `state`, `modify`, `setState`, `identity`, `fail`, `attempt`, `suspend`, `delay`
  - **Messaging**: `tell`, `tellSelf`, `ask` for actor communication
  - **Logging**: `log`, `logError`, `logState` for debugging
  - **Documentation**: Comprehensive guides with failure semantics, cancellation semantics, and evaluation strategy

- **3-Tier Ask Pattern**: Flexible request-response API with multiple access patterns
  - **Tier 1 - Direct Future**: `CompletableFuture<Response> future = system.ask(pid, request, timeout)`
    - Raw CompletableFuture for maximum flexibility
    - Compose with other futures using standard Java API
  - **Tier 2 - Reply Wrapper**: `Reply<Response> reply = pid.ask(request, timeout)`
    - Convenience methods: `get()`, `getOrElse(default)`, `getOrThrow()`
    - Functional operations: `map()`, `flatMap()`, `filter()`, `recover()`
    - Wraps CompletableFuture with ergonomic API
  - **Tier 3 - Effect Integration**: `Effect.ask(pid, request, timeout)`
    - Seamless integration with Effect monad
    - Automatic error handling and state threading
    - Suspension point for virtual threads
  - All tiers share the same underlying promise-based implementation
  - Choose the right abstraction level for your use case

### Changed
- **Effect Type Signature**: Simplified from `Effect<State, Message, Result>` to `Effect<State, Error, Result>`
  - Message type moved to match level: `Effect.<S, E, R, Message>match()`
  - Cleaner type signatures for effect composition
  - Error type is now explicit (typically `Throwable` or custom exception types)

### Deprecated
- **Legacy Mailbox Configuration Classes**: Deprecated mailbox-related classes in `com.cajunsystems.config` package
  - `MailboxConfig` → moved to `com.cajunsystems.mailbox.config.MailboxConfig`
  - `ResizableMailboxConfig` → moved to `com.cajunsystems.mailbox.config.ResizableMailboxConfig`
  - `MailboxProvider` → moved to `com.cajunsystems.mailbox.config.MailboxProvider`
  - `DefaultMailboxProvider` → moved to `com.cajunsystems.mailbox.config.DefaultMailboxProvider`
  - These classes have been moved as part of the modularization effort
  - The old classes will be removed in v0.5.0
  - Migration: Update imports from `com.cajunsystems.config.*` to `com.cajunsystems.mailbox.config.*`
  - Both old and new classes are functionally identical during the deprecation period

### Documentation
- Added **Actor ID Strategies Guide** (`docs/actor_id_strategies.md`) - Comprehensive guide to actor ID management
  - Complete reference for all 8 template placeholders
  - Detailed examples for each ID strategy
  - Best practices and use cases
  - Hierarchical ID patterns
  - Multi-tenant and microservice architecture examples
- Updated **README.md** with Actor ID Strategies section
  - Quick reference for all ID methods
  - Priority system explanation
  - Strategy comparison table
  - Link to detailed guide
- Added **Effect Monad Guide** (`docs/effect_monad_guide.md`) - Beginner-friendly introduction
- Added **Effect API Reference** (`docs/effect_monad_api.md`) - Complete API documentation
- Added **Functional Actor Evolution** (`docs/functional_actor_evolution.md`) - Advanced patterns
- Updated **README.md** with Effect examples and Virtual Threads advantages
- Added Mermaid diagrams for effect pipeline visualization

## [0.3.1] - 2025-11-24

### Fixed
- **StatefulActor Ask Pattern Bug**: Fixed critical bug where `getSender()` returned empty Optional in direct `StatefulActor` subclasses when using the ask pattern
  - **Root Cause**: `StatefulActor` processes messages asynchronously via `CompletableFuture`, and the sender context was captured in `asyncSenderContext` ThreadLocal but `getSender()` was inherited from base `Actor` class which used a different ThreadLocal (`senderContext`)
  - **Solution**: Override `getSender()` in `StatefulActor` to use `asyncSenderContext` instead of parent's `senderContext`, ensuring sender context is preserved across async boundaries
  - **Impact**: Ask pattern now works correctly with direct `StatefulActor` subclasses (e.g., `class MyActor extends StatefulActor<State, Message>`)
  - **Note**: `StatefulHandler`-based actors were not affected as `StatefulHandlerActor` already correctly implemented `getSender()` using `asyncSenderContext`
  - **Files Modified**: 
    - `StatefulActor.java`: Added `getSender()` override and `Optional` import
  - **Tests Added**:
    - `ActorAskPatternTest.java`: New test suite for direct `Actor` subclasses with ask pattern
    - `StatefulActorAskPatternTest.testAskPatternWithDirectStatefulActorSubclass()`: Test for direct `StatefulActor` subclasses

## [0.3.0] - 2025-11-23

### Changed
- **Promise-Based Ask Pattern**: Completely refactored the ask pattern from an actor-based approach to a **pure promise-based implementation** using CompletableFuture registry
  - **Performance**: ~100x faster - eliminated temporary actor creation/destruction overhead (~100μs → ~1μs per request)
  - **Reliability**: Zero race conditions - no thread startup timing issues
  - **Simplicity**: Direct future completion instead of actor lifecycle management
  - **Architecture**: 
    - Removed temporary "reply actor" spawning for each ask request
    - Added `PendingAskRequest` record to hold futures, timeouts, and completion flags
    - Added `ConcurrentHashMap<String, PendingAskRequest<?>>` registry for pending requests
    - Request IDs now use `"ask-" + UUID` pattern for easy identification
    - `routeMessage()` intercepts ask responses and completes futures directly
  - **Cleanup**: Proper timeout handling and shutdown cleanup of pending requests
  - **API**: Public API remains unchanged - transparent improvement
  - **Documentation**: Updated README.md and all docs to reflect promise-based implementation

- **High-Performance Mailbox Implementations**: Refactored mailbox layer for 2-10x throughput improvement
  - **New Mailbox Abstraction**: Created `Mailbox<T>` interface to decouple core from specific queue implementations
  - **LinkedMailbox** (Default): Uses `LinkedBlockingQueue` - 2-3x faster than old `ResizableBlockingQueue`
    - Lock-free optimizations for common cases (CAS operations)
    - Bounded or unbounded capacity
    - Good general-purpose performance (~100ns per operation)
  - **MpscMailbox** (High-Performance): Uses JCTools `MpscUnboundedArrayQueue` - 5-10x faster
    - True lock-free multi-producer, single-consumer
    - Minimal allocation overhead (~20-30ns per operation)
    - Optimized for high-throughput CPU-bound workloads
  - **Workload-Specific Selection**: `DefaultMailboxProvider` automatically chooses optimal mailbox based on workload type
    - `IO_BOUND` → LinkedMailbox (10K capacity, large buffer for bursty I/O)
    - `CPU_BOUND` → MpscMailbox (unbounded, highest throughput)
    - `MIXED` → LinkedMailbox (user-defined capacity)

- **Polling Optimization**: Reduced polling timeout from 100ms → 1ms
  - 99% reduction in empty-queue latency
  - Faster actor responsiveness
  - Minimal CPU overhead (virtual threads park efficiently)
  - Removed unnecessary `Thread.yield()` calls (not needed with virtual threads)

- **Logging Dependencies**: Changed SLF4J from bundled dependency to API-only dependency
  - **Breaking Change**: Users must now provide their own logging implementation (e.g., Logback, Log4j2)
  - SLF4J API is still used for all internal logging
  - Users must add Logback (or preferred SLF4J implementation) to their project dependencies
  - Example configuration files available in documentation
  - Provides flexibility for users to configure logging according to their needs

### Added
- **MailboxProcessor CountDownLatch**: Added thread readiness synchronization to ensure actor threads are running before `start()` returns, reducing timing issues during actor initialization
- **Mailbox Interface**: New `com.cajunsystems.mailbox.Mailbox<T>` abstraction for pluggable mailbox strategies
- **Persistence Truncation Modes**: Added configurable journal truncation strategies for stateful actors
  - **OFF**: Disable automatic truncation (journals grow indefinitely)
  - **SYNC_ON_SNAPSHOT**: Truncate journals synchronously during snapshot lifecycle (default)
    - Keeps configurable number of messages behind latest snapshot (default: 500)
    - Maintains minimum number of recent messages per actor (default: 5,000)
  - **ASYNC_DAEMON**: Truncate journals asynchronously using background daemon
    - Non-blocking truncation with configurable interval (default: 5 minutes)
    - Reduces impact on actor message processing performance
  - Configuration via `PersistenceTruncationConfig.builder()` with fluent API
  - Helps manage disk space and improve recovery time for long-running stateful actors
- **Performance Benchmarks**: Added comprehensive JMH benchmarks comparing actors vs threads vs structured concurrency
  - Fair benchmark methodology (pre-created actors)
  - Workload-specific performance validation
  - Detailed performance analysis in `docs/performance_improvements.md`
- **Module Breakdown** (In Progress): Started modularization of the library into separate Maven artifacts
  - `cajun-core`: Core actor abstractions and interfaces
  - `cajun-mailbox`: Mailbox implementations (LinkedMailbox, MpscMailbox)
  - `cajun-persistence`: Persistence layer with journaling and snapshots
  - `cajun-cluster`: Cluster and remote actor support
  - `cajun-system`: Main ActorSystem implementation (combines all modules)
  - `test-utils`: Testing utilities for async actor testing
  - Note: Module separation is ongoing - all functionality currently available through main `cajun` artifact

### Fixed
- **Ask Pattern Race Condition**: Eliminated race condition where reply actors might not be ready to receive responses (no longer relevant with promise-based approach)
- **Lock Contention**: Eliminated synchronized lock bottleneck in old `ResizableBlockingQueue` causing 5.5x slowdown in batch processing

### Deprecated
- **ResizableBlockingQueue**: Deprecated in favor of `LinkedMailbox` and `MpscMailbox` - still works but logs deprecation warning
- **ResizableMailboxConfig**: Still supported but logs deprecation warning

### Performance
- **Ask Pattern**: ~100x faster (100μs → 1μs per request)
- **Batch Processing**: 2-5x throughput improvement with new mailbox implementations
- **Memory**: 50% reduction in per-message overhead with MpscMailbox
- **GC Pressure**: Significantly reduced with chunked array allocation
- **Overall**: Actor overhead now <2x baseline (threads) for pre-created actors, down from 5.5x-18x

## [0.1.4] - 2025-11-01

### Added
- **Test-Utils Module**: New dedicated testing utilities module for writing cleaner, more reliable async tests
  - `AsyncAssertion`: Utility for polling conditions with configurable timeouts and intervals, replacing manual `Thread.sleep()` and polling loops
  - `MessageCapture`: Helper for capturing and asserting on messages sent to actors
  - `PerformanceAssertion`: Utilities for performance testing and benchmarking
  - `AskTestHelper`: Simplified testing utilities for ask pattern interactions
  - `TestPid`: Mock Pid implementation for testing without a full ActorSystem
- **ActorContext Logger**: Added `getLogger()` method to `ActorContext` that provides a pre-configured logger with automatic actor ID context for consistent logging across all actors
- **ReplyingMessage Interface**: Added standardized interface for request-response patterns with strong type contracts. Includes `reply()` convenience method on `ActorContext` for cleaner code
- **Documentation**: Added "ActorContext Convenience Features" section to README documenting `tellSelf()`, `getLogger()`, and `ReplyingMessage` patterns

### Changed
- **Actor Logging**: Each actor now has a dedicated logger instance initialized with the actor's class name and ID for better traceability
- **Test Refactoring**: Refactored 5 core test files to use test-utils library
  - Replaced 20+ `Thread.sleep()` calls with `AsyncAssertion.eventually()`
  - Replaced 6 `CountDownLatch` patterns with `AtomicBoolean` + `AsyncAssertion`
  - Eliminated manual polling loops in favor of declarative async assertions
  - Tests are now faster, more reliable, and easier to understand

### Fixed
- **Test Reliability**: Improved test stability by removing arbitrary sleep delays and using condition-based waiting

## [0.1.3] - 2025-10-28

### Fixed
- **Virtual Thread Keep-Alive**: Fixed JVM premature exit issue when using virtual threads (default configuration). Virtual threads are always daemon threads in Java and cannot be made non-daemon, causing the JVM to exit immediately after main() completes. Implemented a non-daemon keep-alive platform thread that blocks on a CountDownLatch until `system.shutdown()` is called, ensuring the JVM stays alive while actors are running.

### Added
- **Keep-Alive Mechanism**: Added `actor-system-keepalive` thread in ActorSystem that keeps the JVM alive when using virtual threads
- **Test Examples**: Added diagnostic test examples to verify JVM lifecycle behavior
  - `ThreadDiagnosticTest.java`: Shows all active threads and their daemon status
  - `SimpleLivenessTest.java`: Minimal test demonstrating JVM stays alive after main() exits
  - `KeepAliveWithShutdownTest.java`: Demonstrates proper shutdown behavior with automatic cleanup
- **Gradle Task**: Added `runExample` task to easily run example classes from the test directory

### Changed
- **Enhanced Documentation**: 
  - Updated "Actor System Lifecycle" section to explain the keep-alive thread mechanism
  - Clarified that virtual threads are always daemon threads and require special handling
  - Updated all example documentation to reference the keep-alive thread
  - Removed misleading comments about platform thread daemon status keeping JVM alive

## [0.1.2] - 2025-10-28

### Deprecated
- This version contained an incomplete fix attempt using non-daemon platform threads, which was ineffective with virtual threads. Use version 0.1.3 or later.

### Fixed
- **Virtual Thread Keep-Alive**: Fixed JVM premature exit issue when using virtual threads (default configuration). Virtual threads are always daemon threads in Java, so the JVM would exit immediately after main() completes. Implemented a non-daemon keep-alive thread that blocks until `system.shutdown()` is called, ensuring the JVM stays alive while actors are running.

### Added
- **Keep-Alive Mechanism**: Added `actor-system-keepalive` thread that keeps the JVM alive when using virtual threads
- **Test Examples**: Added diagnostic test examples to verify JVM lifecycle behavior
  - `ThreadDiagnosticTest.java`: Shows all active threads and their daemon status
  - `SimpleLivenessTest.java`: Minimal test demonstrating JVM stays alive after main() exits
  - `KeepAliveWithShutdownTest.java`: Demonstrates proper shutdown behavior

### Changed
- **Enhanced Documentation**: 
  - Added "Actor System Lifecycle" section explaining JVM lifecycle behavior
  - Clarified that explicit `system.shutdown()` is required to exit the JVM
  - Documented virtual thread support and keep-alive mechanism
  - Added examples demonstrating lifecycle management

## [0.1.1] - 2025-10-28

### Fixed
- **Ask Pattern ClassCastException**: Fixed a critical bug where using `actorSystem.ask()` would cause a `ClassCastException` due to `AskPayload` wrapper type mismatch. The system now automatically unwraps `AskPayload` messages and provides sender context via `getSender()`, allowing actors to work with their natural message types.

### Changed
- **Improved Ask Pattern API**: Actors no longer need to handle `AskPayload<T>` wrapper types. Instead, they receive their natural message types (e.g., `String`) and use `context.getSender()` to reply to ask requests.
- **Enhanced Documentation**: 
  - Added comprehensive Quick Start example showing ActorSystem instantiation
  - Clarified ask pattern usage with clear examples
  - Updated all ask pattern documentation to reflect the automatic unwrapping behavior
  - Added complete working examples for request-response patterns

### Added
- `ActorContext.getSender()`: New method to retrieve the sender Pid for ask pattern replies
- `Actor.getSender()`: Public method to access sender context (returns `null` for regular `tell()` messages)
- Internal `MessageWithSender` wrapper for transparent sender context propagation

## [0.1.0] - 2025-10-XX

### Added
- **Core Actor System**: Complete implementation of the actor model with message passing
- **Handler-based API**: Clean interface-based approach with `Handler<Message>` and `StatefulHandler<State, Message>`
- **Stateful Actors**: Support for actors with persistent state
- **Ask Pattern**: Request-response pattern with `CompletableFuture` support
- **Backpressure Management**: Configurable backpressure strategies and monitoring
- **Thread Pool Configuration**: Flexible thread pool configuration with workload optimization presets
  - Virtual threads (default for I/O-bound)
  - Fixed thread pools (for CPU-bound)
  - Work-stealing pools (for mixed workloads)
- **Mailbox Configuration**: Pluggable mailbox providers with resizable queues
- **Supervision Strategies**: Error handling with RESUME, RESTART, STOP, and ESCALATE strategies
- **Actor Hierarchies**: Parent-child relationships with supervision
- **Persistence Support**: 
  - State snapshots
  - Message journaling
  - Recovery strategies
  - Pluggable storage backends
- **Remote Actors** (Partial): Initial implementation of remote actor communication
- **Performance Optimizations**:
  - Batched message processing
  - Configurable batch sizes
  - High-throughput message passing
- **Comprehensive Testing**: Unit tests and performance benchmarks

### Documentation
- Complete README with examples
- API documentation
- Performance tuning guide
- Configuration examples

[0.1.3]: https://github.com/cajunsystems/cajun/compare/v0.1.2...v0.1.3
[0.1.2]: https://github.com/cajunsystems/cajun/compare/v0.1.1...v0.1.2
[0.1.1]: https://github.com/cajunsystems/cajun/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/cajunsystems/cajun/releases/tag/v0.1.0

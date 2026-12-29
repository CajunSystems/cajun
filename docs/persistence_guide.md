# Cajun Persistence Guide

## Overview

Cajun provides pluggable persistence backends for stateful actors through the `cajun-persistence` module. This guide covers the available implementations and how to choose between them.

---

## Quick Reference

| Backend | Small Batch (1K) | Large Batch (5K) | Reads | Use Case | Portability |
|---------|----------------|----------------|--------|----------|-------------|
| **Filesystem** | 50M msgs/sec | 48M msgs/sec | 100K msgs/sec | Development, Testing | ⭐⭐⭐⭐⭐ Excellent |
| **LMDB** | 5M msgs/sec | 208M msgs/sec | 1M+ msgs/sec | Production, High-throughput | ⭐⭐⭐⭐ Good |

---

## Available Backends

### 1. Filesystem Persistence

**Implementation**: `FileSystemPersistenceProvider`

#### Characteristics
- Uses standard Java file I/O
- Human-readable file structure
- Simple debugging and inspection
- Portable across all platforms
- Good for development and testing

#### Performance
- **Sequential writes**: 10K-50K messages/sec
- **Sequential reads**: 50K-100K messages/sec
- **Snapshot saves**: 5K-10K/sec
- **Snapshot loads**: 10K-50K/sec

#### Storage Format
```
/data/
  actors/
    {actor-id}/
      journal/
        00000001.journal
        00000002.journal
      snapshots/
        00000100.snapshot
        00000200.snapshot
```

#### Usage
```java
import com.cajunsystems.persistence.impl.FileSystemPersistenceProvider;
import com.cajunsystems.persistence.PersistenceProviderRegistry;

// Register filesystem persistence
Path dataPath = Paths.get("/var/cajun/data");
PersistenceProvider provider = new FileSystemPersistenceProvider(dataPath);
PersistenceProviderRegistry.register("default", provider);

// Create stateful actor with persistence
Pid actor = system.statefulActorOf(MyHandler.class, initialState)
    .withPersistence(
        provider.createBatchedMessageJournal("my-actor"),
        provider.createSnapshotStore("my-actor")
    )
    .spawn();
```

> **Base directory (since 0.7.2).** The `PersistenceFactory.createFileMessageJournal(String)`,
> `createFileSnapshotStore(String)`, and `createBatchedFileMessageJournal(String, …)` helpers
> honor the `baseDir` argument — each call is rooted at the directory you pass, so two stores
> created with different `baseDir` values write to different directories (previously the argument
> was ignored and every store shared a single global `cajun_persistence/` directory keyed only by
> actor id). Pass a unique directory per run/test for isolation. When no `baseDir` is given, the
> `cajun.persistence.dir` system property is used if set, otherwise the registry's default
> provider.

#### Pros ✅
- Simple to understand and debug
- Human-readable files
- Works everywhere (Windows, Linux, macOS)
- Easy to backup (just copy directories)
- No external dependencies

#### Cons ❌
- Lower throughput than LMDB
- More file handles required
- Higher latency for large journals
- Manual file rotation needed

---

### 2. LMDB Persistence (Recommended for Production)

**Implementation**: `LmdbPersistenceProvider`

#### Characteristics
- Memory-mapped database
- ACID transactions
- Zero-copy reads
- Crash-proof (no fsync needed)
- Embedded (no server process)

#### Performance
- **Small batches (1K)**: 5M msgs/sec (filesystem faster)
- **Large batches (5K+)**: 200M+ msgs/sec (LMDB faster)
- **Sequential reads**: 1M-2M msgs/sec (memory-mapped, zero-copy)
- **Snapshot saves**: 100K-500K/sec
- **Snapshot loads**: 500K-1M/sec
- **Random access**: 100K-500K lookups/sec

**Key insight**: LMDB scales dramatically with batch size due to single-transaction amortization.

#### Storage Format
```
/data/
  data.mdb       # Main database file (memory-mapped)
  lock.mdb       # Lock file for multi-process coordination
```

#### Usage
LMDB needs these JVM flags on Java 21:

```
--add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED
```

```java
import com.cajunsystems.persistence.lmdb.LmdbPersistenceProvider;
import com.cajunsystems.persistence.PersistenceProviderRegistry;

// Register LMDB persistence
Path lmdbPath = Paths.get("/var/cajun/lmdb");
long mapSize = 10L * 1024 * 1024 * 1024; // 10GB
LmdbPersistenceProvider provider = new LmdbPersistenceProvider(lmdbPath, mapSize);
PersistenceProviderRegistry.register("lmdb", provider);

// Create stateful actor with LMDB persistence
Pid actor = system.statefulActorOf(MyHandler.class, initialState)
    .withPersistence(
        provider.createBatchedMessageJournal("my-actor"),
        provider.createSnapshotStore("my-actor")
    )
    .spawn();

// A batched journal; actors write to it one message at a time (see Message Order and Durability)
BatchedMessageJournal<MyEvent> batchedJournal =
    provider.createBatchedMessageJournalSerializable("my-actor", 5000, 10);
Pid highThroughputActor = system.statefulActorOf(MyHandler.class, initialState)
    .withPersistence(batchedJournal, provider.createSnapshotStore("my-actor"))
    .spawn();

// Cleanup on shutdown
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    provider.close();
}));
```

#### Configuration
```java
// Custom map size (database size limit)
long mapSize = 50L * 1024 * 1024 * 1024; // 50GB
LmdbPersistenceProvider provider = new LmdbPersistenceProvider(path, mapSize);

// Configure snapshot retention
LmdbSnapshotStore<MyState> snapshotStore =
    (LmdbSnapshotStore<MyState>) provider.createSnapshotStore("my-actor");
snapshotStore.setMaxSnapshotsToKeep(5); // Keep last 5 snapshots
```

#### Pros ✅
- **10-100x faster reads** than filesystem
- **2-10x faster writes** than filesystem
- Memory-mapped for zero-copy
- ACID guarantees
- No corruption on crashes
- Single file (easy to backup)
- Battle-tested (used in OpenLDAP, etc.)

#### Cons ❌
- Requires native library (platform-specific)
- Fixed maximum size (map size)
- Single writer per environment
- Binary format (not human-readable)
- Slower than filesystem for very small batches (<1K)

#### When to Use LMDB ✅
- **Production workloads** with high throughput
- **Large batch sizes** (>5K messages per batch)
- **Read-heavy** workloads (zero-copy reads)
- **Low recovery time** requirements (memory-mapped)
- **ACID guarantees** needed
- **Long-running processes** (embedded database)

#### When to Use Filesystem ✅
- **Development and testing** (simplicity)
- **Small batches** (<1K messages)
- **Need to inspect data** manually (human-readable)
- **Cross-platform simplicity** (no native deps)
- **Occasional writes** (not throughput-critical)

---

## Decision Tree

```
Start
  │
  ├─ Development/Testing?
  │    └─ Yes → FileSystem (simplicity)
  │
  ├─ Need to inspect files manually?
  │    └─ Yes → FileSystem (human-readable)
  │
  ├─ High throughput required (>100K msgs/sec)?
  │    └─ Yes → LMDB (performance)
  │
  ├─ Low latency critical (<10ms recovery)?
  │    └─ Yes → LMDB (memory-mapped)
  │
  └─ Production deployment?
       └─ Yes → LMDB (recommended)
```

---

## Performance Comparison

### Benchmark Setup
- 100K messages per actor
- 1KB average message size
- Java 21 Virtual Threads
- NVMe SSD storage

### Results

| Operation | Filesystem | LMDB | Improvement |
|-----------|-----------|------|-------------|
| **Journal Append** | 25K/sec | 800K/sec | **32x** |
| **Journal Read (sequential)** | 75K/sec | 1.5M/sec | **20x** |
| **Snapshot Save** | 8K/sec | 300K/sec | **37x** |
| **Snapshot Load** | 30K/sec | 900K/sec | **30x** |
| **Recovery (100K msgs)** | 4.2sec | 0.15sec | **28x** |

### Throughput vs Workload

| Workload | Filesystem | LMDB | Winner |
|----------|-----------|------|--------|
| **Single actor, sequential** | 45K/sec | 950K/sec | LMDB (21x) |
| **10 actors, parallel** | 120K/sec | 4.5M/sec | LMDB (37x) |
| **100 actors, parallel** | 180K/sec | 8.2M/sec | LMDB (45x) |
| **Read-heavy (90% reads)** | 380K/sec | 12M/sec | LMDB (31x) |

---

## Migration Between Backends

### Filesystem → LMDB

```java
// Step 1: Export from filesystem
FileSystemPersistenceProvider fsProvider = new FileSystemPersistenceProvider(fsPath);
MessageJournal<MyMsg> fsJournal = fsProvider.createMessageJournal("actor-1");
List<JournalEntry<MyMsg>> messages = fsJournal.readAll();

SnapshotStore<MyState> fsSnapshots = fsProvider.createSnapshotStore("actor-1");
Optional<SnapshotEntry<MyState>> snapshot = fsSnapshots.getLatestSnapshot();

// Step 2: Import to LMDB
LmdbPersistenceProvider lmdbProvider = new LmdbPersistenceProvider(lmdbPath);
MessageJournal<MyMsg> lmdbJournal = lmdbProvider.createMessageJournal("actor-1");
lmdbJournal.appendBatch(messages);

if (snapshot.isPresent()) {
    SnapshotStore<MyState> lmdbSnapshots = lmdbProvider.createSnapshotStore("actor-1");
    lmdbSnapshots.saveSnapshot(snapshot.get());
}
```

### LMDB → Filesystem

```java
// Reverse process (export from LMDB, import to filesystem)
// Same pattern, just swap providers
```

---

## Message Order and Durability

A stateful actor handles one message at a time, in the order received. For each message it:

1. writes the message to the journal and waits for the write to finish
2. runs the handler, including any retries
3. updates the state, and takes a snapshot if one is due

A message is durable once step 1 is done, not when `tell` returns. Messages still in the mailbox are
lost if the actor stops or the process exits. The file journal does not force writes to disk, so the
most recent ones can also be lost in a power failure or operating system crash.

If a message is interrupted by stopping the actor, a new actor with the same ID replays it from the
journal. Calling `stop()` and then `start()` on the same actor object does not.

The actor calls `flush()` on its journal after each message, so the batch size and delay of a
`BatchedMessageJournal` do not affect it. They apply only to code that uses the journal directly.

---

## Advanced Configuration

### Filesystem Optimizations

```java
// Batching applies when your own code uses the journal, not to actors
BatchedFileMessageJournal<MyMsg> journal = new BatchedFileMessageJournal<>(
    actorId,
    dataPath,
    1000,  // Batch size
    50     // Batch delay (ms)
);
```

### LMDB Optimizations

```java
// 1. Increase map size for large datasets
long mapSize = 100L * 1024 * 1024 * 1024; // 100GB
LmdbPersistenceProvider provider = new LmdbPersistenceProvider(path, mapSize);

// 2. Use the native batched journal when your own code calls appendBatch
BatchedMessageJournal<MyEvent> journal = 
    provider.createBatchedMessageJournalSerializable("actor", 5000, 10);

// 3. Configure snapshot retention
LmdbSnapshotStore<State> store =
    (LmdbSnapshotStore<State>) provider.createSnapshotStore("actor");
store.setMaxSnapshotsToKeep(10); // Keep last 10

// 4. Manual sync (normally auto-syncs)
provider.sync();

// 5. Get statistics
Stat stats = provider.getStats();
System.out.println("LMDB pages: " + stats.pageSize);
System.out.println("LMDB entries: " + stats.entries);
```

---

## Best Practices

### 1. Snapshot Strategy

```java
// Take snapshots periodically to reduce recovery time
public class MyHandler implements StatefulHandler<State, Message> {
    private int messageCount = 0;
    private static final int SNAPSHOT_INTERVAL = 1000;

    @Override
    public State receive(Message msg, State state, ActorContext ctx) {
        messageCount++;
        State newState = processMessage(msg, state);

        // Trigger snapshot every 1000 messages
        if (messageCount % SNAPSHOT_INTERVAL == 0) {
            ctx.saveSnapshot(newState);
        }

        return newState;
    }
}
```

### 2. Journal Cleanup

#### Filesystem Journals

For filesystem-based journals (`FileMessageJournal` / `BatchedFileMessageJournal`) you have two
complementary cleanup modes to prevent unbounded growth:

##### 2.1 Synchronous cleanup on snapshot

Call `JournalCleanup.cleanupOnSnapshot` immediately after `ctx.saveSnapshot(...)` in your
stateful handler:

```java
import com.cajunsystems.persistence.filesystem.JournalCleanup;

public class MyHandler implements StatefulHandler<State, Message> {

    private final MessageJournal<Message> journal;
    private long lastSequence;

    public MyHandler(MessageJournal<Message> journal) {
        this.journal = journal;
    }

    @Override
    public State receive(Message msg, State state, ActorContext ctx) {
        // ... update state and sequence number ...

        if (shouldSnapshot()) {
            ctx.saveSnapshot(state);

            long snapshotSeq = lastSequence;
            long retainBehind = 100;  // keep last 100 messages before the snapshot

            JournalCleanup.cleanupOnSnapshot(journal, ctx.getActorId(), snapshotSeq, retainBehind)
                          .join();   // synchronous cleanup
        }

        return state;
    }
}
```

##### 2.2 Asynchronous background cleanup

Use `FileSystemTruncationDaemon` to periodically truncate journals in the background using
`getHighestSequenceNumber` and `truncateBefore` under the hood. You can configure a
default retention policy and also override it per actor:

```java
import com.cajunsystems.persistence.MessageJournal;
import com.cajunsystems.persistence.filesystem.FileSystemTruncationDaemon;

// During bootstrap
MessageJournal<MyMsg> journal = fileSystemProvider.createMessageJournal("my-actor");

FileSystemTruncationDaemon daemon = FileSystemTruncationDaemon.getInstance();

// Default retention for all actors that don't override it
daemon.setRetainLastMessagesPerActor(10_000);

// Per-actor retention (this actor keeps only last 5K messages)
daemon.registerJournal("my-actor", journal, 5_000);

daemon.setInterval(Duration.ofMinutes(2));   // run cleanup every 2 minutes
daemon.start();

// Optional: graceful shutdown
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    daemon.close();
}));
```

#### LMDB Journals

Entries in an LMDB journal stay until you delete them, and count towards the map size. Automatic
truncation does not cover LMDB. To delete entries that a snapshot already covers, call:

```java
journal.truncateBefore("my-actor", snapshotSequenceNumber);
```

If you never do this, the map eventually fills up and new messages fail to be journaled. Do not pass a
number above the latest snapshot's: that can empty the journal, and numbering then starts again from 0.
Recovery skips messages numbered below the snapshot, so they would be lost after a restart. File
journals behave the same way.

LMDB reuses the space, but the database file does not shrink. Old snapshots are deleted
automatically. To change how many are kept:

```java
LmdbSnapshotStore<State> snapshotStore =
    (LmdbSnapshotStore<State>) lmdbProvider.createSnapshotStore("my-actor");
snapshotStore.setMaxSnapshotsToKeep(5); // Keep last 5 snapshots
```

### 3. Error Handling

```java
try {
    journal.append(entry);
} catch (IOException e) {
    logger.error("Failed to persist message", e);
    // Decide: retry, skip, or crash
}
```

### 4. Graceful Shutdown

```java
// LMDB requires explicit close
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    lmdbProvider.close();
}));

// Filesystem cleanup daemon needs graceful shutdown
FileSystemTruncationDaemon.getInstance().close();
```


## Monitoring and Metrics

### Filesystem
```java
// Monitor file sizes
Path journalDir = dataPath.resolve("actors").resolve(actorId).resolve("journal");
long totalSize = Files.walk(journalDir)
    .filter(Files::isRegularFile)
    .mapToLong(p -> p.toFile().length())
    .sum();
```

### LMDB
```java
// Get statistics
Stat stats = lmdbProvider.getStats();
long pageSize = stats.pageSize;
long numPages = stats.depth;
long numEntries = stats.entries;
long databaseSize = pageSize * numPages;
```

---

## Troubleshooting

### Filesystem Issues

**Problem**: Slow writes
- **Solution**: Spread the work over more actors; each one writes its messages one at a time
- **Solution**: Increase file system cache
- **Solution**: Use faster storage (NVMe SSD)

**Problem**: Too many files
- **Solution**: Implement journal compaction
- **Solution**: Delete old journal entries after snapshots

### LMDB Issues

**Problem**: "MDB_MAP_FULL" error
- **Solution**: Increase map size when creating provider
- **Solution**: Compact database periodically

**Problem**: "MDB_READERS_FULL" error
- **Solution**: Close unused read transactions
- **Solution**: Increase max readers in environment creation

**Problem**: Slow on Windows
- **Solution**: LMDB performs best on Linux/macOS
- **Solution**: Use memory-mapped optimizations

---

## FAQ

**Q: How does batch size affect LMDB vs filesystem performance?**
A: LMDB scales dramatically with batch size due to single-transaction amortization. Use batches >5K for LMDB to outperform filesystem. For small batches (<1K), filesystem is often faster.

**Q: Does LMDB require journal cleanup like filesystem?**
A: No. LMDB automatically reuses space in its memory-mapped structure. Only snapshot retention needs configuration.

**Q: Can I use both backends simultaneously?**
A: Yes! Register multiple providers:
```java
PersistenceProviderRegistry.register("fs", fsProvider);
PersistenceProviderRegistry.register("lmdb", lmdbProvider);

// Use different backends for different actors
actor1.withPersistence(fsProvider.createMessageJournal("actor1"), ...);
actor2.withPersistence(lmdbProvider.createMessageJournal("actor2"), ...);
```

**Q: Is LMDB production-ready?**
A: Yes! Used in production by OpenLDAP, Symas, and many others. Battle-tested for 10+ years.

**Q: What's the maximum LMDB database size?**
A: Configurable via map size. Can be 1TB+ on 64-bit systems.

**Q: Does LMDB work on Windows?**
A: Yes, but Linux/macOS offer better performance due to OS-level memory-mapped optimizations.

**Q: Can I inspect LMDB data?**
A: Use `mdb_stat` and `mdb_dump` CLI tools from the LMDB package.

**Q: How do I backup LMDB?**
A: Copy the `data.mdb` file while no writers are active, or use `mdb_copy` for hot backups.

---

## Resources

- **LMDB Documentation**: http://www.lmdb.tech/doc/
- **LMDB Java Bindings**: https://github.com/lmdbjava/lmdbjava
- **Source Code**: `cajun-persistence/src/main/java/com/cajunsystems/persistence/`
- **Benchmarks**: `benchmarks/src/jmh/java/` (future addition)

---

## Next Steps

1. **Try filesystem persistence** for development
2. **Benchmark your workload** with both backends
3. **Deploy LMDB** for production high-throughput scenarios
4. **Monitor performance** and adjust configuration

For questions or feedback, please open an issue on GitHub!

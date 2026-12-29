package com.cajunsystems.persistence.lmdb;

import com.cajunsystems.persistence.SnapshotEntry;
import com.cajunsystems.persistence.SnapshotStore;
import org.lmdbjava.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static java.nio.ByteBuffer.allocateDirect;

/**
 * LMDB-based snapshot store for fast state recovery.
 *
 * Performance characteristics:
 * - Write: ~100K-500K snapshots/sec
 * - Read: ~500K-1M snapshots/sec (memory-mapped)
 * - Point lookups: ~1-2 million/sec
 * - Automatic deduplication via key overwriting
 *
 * Key format: see {@link LmdbKeys}
 * Value format: Serialized SnapshotEntry
 *
 * Strategy:
 * - Latest snapshot stored with highest sequence number
 * - Older snapshots retained for recovery options
 * - Configurable retention policy (keep last N)
 *
 * @param <S> The type of state stored
 * @since 0.2.0
 */
public class LmdbSnapshotStore<S extends Serializable> implements SnapshotStore<S> {
    private static final Logger logger = LoggerFactory.getLogger(LmdbSnapshotStore.class);

    private final String actorId;
    private final Env<ByteBuffer> env;
    private final Dbi<ByteBuffer> db;
    private final LmdbKeys keys;

    // Buffer configuration
    private static final int VALUE_BUFFER_SIZE = 1024 * 1024; // 1MB max snapshot size

    // Retention configuration
    private int maxSnapshotsToKeep = 3; // Keep last 3 snapshots by default

    public LmdbSnapshotStore(String actorId, Env<ByteBuffer> env, Dbi<ByteBuffer> db) {
        this.actorId = actorId;
        this.env = env;
        this.db = db;
        this.keys = new LmdbKeys(actorId, "snapshot");
    }

    /**
     * Sets the maximum number of snapshots to retain.
     * Older snapshots beyond this limit will be deleted.
     *
     * @param maxSnapshots maximum snapshots to keep (minimum 1)
     */
    public void setMaxSnapshotsToKeep(int maxSnapshots) {
        if (maxSnapshots < 1) {
            throw new IllegalArgumentException("Must keep at least 1 snapshot");
        }
        this.maxSnapshotsToKeep = maxSnapshots;
    }

    // Async SnapshotStore API

    @Override
    public CompletableFuture<Void> saveSnapshot(String actorId, S state, long sequenceNumber) {
        return CompletableFuture.runAsync(() -> {
            try {
                saveSnapshot(new SnapshotEntry<>(actorId, state, sequenceNumber));
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    @Override
    public CompletableFuture<Optional<SnapshotEntry<S>>> getLatestSnapshot(String actorId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return getLatestSnapshot();
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    @Override
    public CompletableFuture<Void> deleteSnapshots(String actorId) {
        return CompletableFuture.runAsync(() -> {
            try {
                deleteAllSnapshots();
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    // Legacy synchronous helpers used internally by async API

    public void saveSnapshot(SnapshotEntry<S> snapshot) throws IOException {
        try {
            byte[] valueBytes = serializeSnapshot(snapshot);
            if (valueBytes.length > VALUE_BUFFER_SIZE) {
                throw new IOException("Snapshot too large: " + valueBytes.length +
                                    " bytes (max: " + VALUE_BUFFER_SIZE + ")");
            }

            // Write to LMDB
            try (Txn<ByteBuffer> txn = env.txnWrite()) {
                db.put(txn, keys.key(snapshot.getSequenceNumber()),
                        allocateDirect(valueBytes.length).put(valueBytes).flip());
                deleteOldSnapshots(txn);
                txn.commit();
            }

            logger.debug("Saved snapshot for actor {} at sequence {}", actorId, snapshot.getSequenceNumber());

        } catch (Exception e) {
            throw new IOException("Failed to save snapshot for actor " + actorId, e);
        }
    }

    public Optional<SnapshotEntry<S>> getLatestSnapshot() throws IOException {
        return getSnapshotAtOrBefore(Long.MAX_VALUE);
    }

    public Optional<SnapshotEntry<S>> getSnapshotAtOrBefore(long sequenceNumber) throws IOException {
        try (Txn<ByteBuffer> txn = env.txnRead();
             Cursor<ByteBuffer> cursor = db.openCursor(txn)) {
            if (keys.seekAtOrBefore(cursor, sequenceNumber)) {
                return Optional.of(deserializeSnapshot(LmdbKeys.bytes(cursor.val())));
            }
            return findLegacySnapshot(cursor, sequenceNumber);
        } catch (Exception e) {
            throw new IOException("Failed to get snapshot at/before sequence " + sequenceNumber +
                                " for actor " + actorId, e);
        }
    }

    /**
     * Finds the most recent snapshot written by an older version. Sequence numbers could start again
     * from 0 in those versions, so the time decides. Unreadable snapshots are skipped, unless there is
     * nothing else.
     */
    private Optional<SnapshotEntry<S>> findLegacySnapshot(Cursor<ByteBuffer> cursor, long maxSequence)
            throws IOException {
        SnapshotEntry<S> latest = null;
        Exception unreadable = null;
        boolean found = keys.seekLegacy(cursor);
        while (found) {
            Long sequence = keys.legacySequence(cursor);
            if (sequence != null && sequence <= maxSequence) {
                try {
                    SnapshotEntry<S> snapshot = deserializeSnapshot(LmdbKeys.bytes(cursor.val()));
                    if (latest == null || snapshot.getTimestamp().isAfter(latest.getTimestamp())) {
                        latest = snapshot;
                    }
                } catch (Exception e) {
                    logger.warn("Skipping unreadable snapshot of actor {} at sequence {}", actorId, sequence, e);
                    unreadable = e;
                }
            }
            found = cursor.next() && keys.isInLegacyRange(cursor);
        }
        if (latest == null && unreadable != null) {
            throw new IOException("No snapshot of actor " + actorId + " can be read", unreadable);
        }
        return Optional.ofNullable(latest);
    }

    /**
     * Gets all snapshots, oldest first. Snapshots written by older versions are not included.
     */
    public List<SnapshotEntry<S>> getAllSnapshots() throws IOException {
        List<SnapshotEntry<S>> snapshots = new ArrayList<>();

        try (Txn<ByteBuffer> txn = env.txnRead();
             Cursor<ByteBuffer> cursor = db.openCursor(txn)) {
            boolean found = keys.seekAtOrAfter(cursor, Long.MIN_VALUE);
            while (found) {
                snapshots.add(deserializeSnapshot(LmdbKeys.bytes(cursor.val())));
                found = cursor.next() && keys.isOwn(cursor);
            }
        } catch (Exception e) {
            throw new IOException("Failed to get all snapshots for actor " + actorId, e);
        }

        return snapshots;
    }

    public void deleteSnapshot(long sequenceNumber) throws IOException {
        try (Txn<ByteBuffer> txn = env.txnWrite()) {
            db.delete(txn, keys.key(sequenceNumber));
            txn.commit();

            logger.debug("Deleted snapshot at sequence {} for actor {}", sequenceNumber, actorId);
        } catch (Exception e) {
            throw new IOException("Failed to delete snapshot for actor " + actorId, e);
        }
    }

    public void deleteAllSnapshots() throws IOException {
        try (Txn<ByteBuffer> txn = env.txnWrite()) {
            try (Cursor<ByteBuffer> cursor = db.openCursor(txn)) {
                boolean found = keys.seekAtOrAfter(cursor, Long.MIN_VALUE);
                while (found) {
                    cursor.delete();
                    found = cursor.next() && keys.isOwn(cursor);
                }

                found = keys.seekLegacy(cursor);
                while (found) {
                    if (keys.legacySequence(cursor) != null) {
                        cursor.delete();
                    }
                    found = cursor.next() && keys.isInLegacyRange(cursor);
                }
            }
            txn.commit();

            logger.debug("Deleted all snapshots for actor {}", actorId);
        } catch (Exception e) {
            throw new IOException("Failed to delete all snapshots for actor " + actorId, e);
        }
    }

    public void close() {
        // LMDB environment manages resources
        logger.debug("Closed snapshot store for actor {}", actorId);
    }

    // Private helper methods

    /** Deletes all but the newest snapshots, as set by {@link #setMaxSnapshotsToKeep}. */
    private void deleteOldSnapshots(Txn<ByteBuffer> txn) {
        List<Long> sequences = new ArrayList<>();
        try (Cursor<ByteBuffer> cursor = db.openCursor(txn)) {
            boolean found = keys.seekAtOrAfter(cursor, Long.MIN_VALUE);
            while (found) {
                sequences.add(keys.sequence(cursor));
                found = cursor.next() && keys.isOwn(cursor);
            }
        }
        for (int i = 0; i < sequences.size() - maxSnapshotsToKeep; i++) {
            db.delete(txn, keys.key(sequences.get(i)));
        }
    }

    // Serialization helpers

    private byte[] serializeSnapshot(SnapshotEntry<S> snapshot) throws IOException {
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(snapshot);
            return bos.toByteArray();
        }
    }

    @SuppressWarnings("unchecked")
    private SnapshotEntry<S> deserializeSnapshot(byte[] bytes) throws IOException {
        try (ByteArrayInputStream bis = new ByteArrayInputStream(bytes);
             ObjectInputStream ois = new ObjectInputStream(bis)) {
            return (SnapshotEntry<S>) ois.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("Failed to deserialize snapshot", e);
        }
    }
}

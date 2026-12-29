package com.cajunsystems.persistence.lmdb;

import com.cajunsystems.persistence.JournalEntry;
import com.cajunsystems.persistence.JournalException;
import com.cajunsystems.persistence.MessageJournal;
import org.lmdbjava.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static java.nio.ByteBuffer.allocateDirect;

/**
 * LMDB-based message journal for high-performance event sourcing.
 *
 * Performance characteristics:
 * - Sequential writes: ~500K-1M messages/sec
 * - Sequential reads: ~1M-2M messages/sec
 * - Random access: ~100K-500K lookups/sec
 * - Memory-mapped for zero-copy reads
 * - Automatic crash recovery (ACID)
 *
 * Key format: see {@link LmdbKeys}
 * Value format: Serialized JournalEntry
 *
 * @param <T> The type of messages stored
 * @since 0.2.0
 */
public class LmdbMessageJournal<T extends Serializable> implements MessageJournal<T> {
    private static final Logger logger = LoggerFactory.getLogger(LmdbMessageJournal.class);

    private final String actorId;
    private final Env<ByteBuffer> env;
    private final Dbi<ByteBuffer> db;
    private final LmdbKeys keys;
    private volatile boolean legacyReported = false;

    // Buffer pools for better performance
    private static final int VALUE_BUFFER_SIZE = 64 * 1024; // 64KB

    public LmdbMessageJournal(String actorId, Env<ByteBuffer> env, Dbi<ByteBuffer> db) {
        this.actorId = actorId;
        this.env = env;
        this.db = db;
        this.keys = new LmdbKeys(actorId, "seq");
    }

    // Async MessageJournal API

    @Override
    public CompletableFuture<Long> append(String actorId, T message) {
        // This journal instance is already bound to a specific actorId; ignore parameter
        return CompletableFuture.supplyAsync(() -> {
            try {
                return appendMessages(List.of(message)).get(0);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    @Override
    public CompletableFuture<List<JournalEntry<T>>> readFrom(String actorId, long fromSequenceNumber) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return readFrom(fromSequenceNumber);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    @Override
    public CompletableFuture<Void> truncateBefore(String actorId, long upToSequenceNumber) {
        return CompletableFuture.runAsync(() -> {
            try {
                // deleteUpTo is inclusive; truncateBefore is exclusive
                deleteUpTo(upToSequenceNumber - 1);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    @Override
    public CompletableFuture<Long> getHighestSequenceNumber(String actorId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return getLatestSequenceNumber();
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        });
    }

    /**
     * Appends messages after the last one, in a single transaction.
     *
     * @return the sequence numbers given to the messages
     */
    List<Long> appendMessages(List<T> messages) throws IOException {
        if (messages.isEmpty()) {
            return List.of();
        }
        // LMDB runs one write transaction at a time, so no other append can take the same numbers
        try (Txn<ByteBuffer> txn = env.txnWrite()) {
            long next = findLatestSequenceNumber(txn) + 1;
            List<Long> sequenceNumbers = new ArrayList<>(messages.size());
            for (T message : messages) {
                put(txn, new JournalEntry<>(next, actorId, message));
                sequenceNumbers.add(next++);
            }
            txn.commit();
            return sequenceNumbers;
        } catch (JournalException e) {
            throw e; // Re-throw JournalExceptions as-is
        } catch (Exception e) {
            throw new JournalException.TransactionFailedException("Failed to append to journal for actor " + actorId, e);
        }
    }

    public void append(JournalEntry<T> entry) throws IOException {
        appendBatch(List.of(entry));
    }

    /**
     * Writes entries under their own sequence numbers, in a single transaction. An entry that already
     * has one of these numbers is replaced.
     */
    public void appendBatch(List<JournalEntry<T>> entries) throws IOException {
        if (entries.isEmpty()) {
            return;
        }

        try (Txn<ByteBuffer> txn = env.txnWrite()) {
            for (JournalEntry<T> entry : entries) {
                put(txn, entry);
            }
            txn.commit();
        } catch (JournalException e) {
            throw e; // Re-throw JournalExceptions as-is
        } catch (Exception e) {
            throw new JournalException.TransactionFailedException("Failed to append batch journal entries for actor " + actorId, e);
        }
    }

    private void put(Txn<ByteBuffer> txn, JournalEntry<T> entry) throws IOException {
        byte[] valueBytes = serializeEntry(entry);
        if (valueBytes.length > VALUE_BUFFER_SIZE) {
            throw new JournalException.EntryTooLargeException(valueBytes.length, VALUE_BUFFER_SIZE);
        }
        db.put(txn, keys.key(entry.getSequenceNumber()), allocateDirect(valueBytes.length).put(valueBytes).flip());
    }

    public List<JournalEntry<T>> readFrom(long fromSequenceNumber) throws IOException {
        List<JournalEntry<T>> entries = new ArrayList<>();

        try (Txn<ByteBuffer> txn = env.txnRead();
             Cursor<ByteBuffer> cursor = db.openCursor(txn)) {
            boolean found = keys.seekAtOrAfter(cursor, fromSequenceNumber);
            while (found) {
                entries.add(deserializeEntry(LmdbKeys.bytes(cursor.val())));
                found = cursor.next() && keys.isOwn(cursor);
            }
        } catch (Exception e) {
            throw new IOException("Failed to read journal entries for actor " + actorId, e);
        }

        return entries;
    }

    public List<JournalEntry<T>> readAll() throws IOException {
        return readFrom(0);
    }

    /**
     * Gets the sequence number of the last entry, or -1 if there are none.
     */
    public long getLatestSequenceNumber() throws IOException {
        try (Txn<ByteBuffer> txn = env.txnRead()) {
            return findLatestSequenceNumber(txn);
        } catch (Exception e) {
            // Not reported as "no entries": the actor would start again from sequence 0
            throw new IOException("Failed to read the latest sequence number for actor " + actorId, e);
        }
    }

    private long findLatestSequenceNumber(Txn<ByteBuffer> txn) {
        try (Cursor<ByteBuffer> cursor = db.openCursor(txn)) {
            if (keys.seekAtOrBefore(cursor, Long.MAX_VALUE)) {
                return keys.sequence(cursor);
            }
            return findLatestLegacySequenceNumber(cursor);
        }
    }

    /**
     * Entries written by older versions are never replayed, because some may have been overwritten.
     * New entries are numbered after them, since an old snapshot can have any of their numbers.
     */
    private long findLatestLegacySequenceNumber(Cursor<ByteBuffer> cursor) {
        long latest = -1;
        boolean found = keys.seekLegacy(cursor);
        while (found) {
            Long sequence = keys.legacySequence(cursor);
            if (sequence != null) {
                latest = Math.max(latest, sequence);
            }
            found = cursor.next() && keys.isInLegacyRange(cursor);
        }
        if (latest >= 0 && !legacyReported) {
            legacyReported = true;
            logger.warn("Actor {} has LMDB journal entries from a version that could overwrite them. They will "
                    + "not be replayed; recovery uses the latest snapshot.", actorId);
        }
        return latest;
    }

    public void deleteUpTo(long sequenceNumber) throws IOException {
        try (Txn<ByteBuffer> txn = env.txnWrite()) {
            try (Cursor<ByteBuffer> cursor = db.openCursor(txn)) {
                boolean found = keys.seekAtOrAfter(cursor, Long.MIN_VALUE);
                while (found && keys.sequence(cursor) <= sequenceNumber) {
                    cursor.delete();
                    found = cursor.next() && keys.isOwn(cursor);
                }

                found = keys.seekLegacy(cursor);
                while (found) {
                    Long sequence = keys.legacySequence(cursor);
                    if (sequence != null && sequence <= sequenceNumber) {
                        cursor.delete();
                    }
                    found = cursor.next() && keys.isInLegacyRange(cursor);
                }
            }
            txn.commit();
        } catch (Exception e) {
            throw new IOException("Failed to delete journal entries for actor " + actorId, e);
        }
    }

    @Override
    public void close() {
        // LMDB environment manages resources, nothing to close per journal
        logger.debug("Closed journal for actor {}", actorId);
    }

    // Serialization helpers

    private byte[] serializeEntry(JournalEntry<T> entry) throws IOException {
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(entry);
            return bos.toByteArray();
        }
    }

    @SuppressWarnings("unchecked")
    private JournalEntry<T> deserializeEntry(byte[] bytes) throws IOException {
        try (ByteArrayInputStream bis = new ByteArrayInputStream(bytes);
             ObjectInputStream ois = new ObjectInputStream(bis)) {
            JournalEntry<T> entry = (JournalEntry<T>) ois.readObject();
            return entry;
        } catch (ClassNotFoundException e) {
            throw new JournalException.CorruptedDataException("Failed to deserialize journal entry - class not found", -1, e);
        } catch (Exception e) {
            throw new JournalException.CorruptedDataException("Failed to deserialize journal entry - invalid data format", -1, e);
        }
    }
}

package com.cajunsystems.persistence.lmdb;

import org.lmdbjava.Cursor;
import org.lmdbjava.GetOp;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Keys of one actor's records in an LMDB database, and the cursor moves that stay within them.
 * <p>
 * A key is the length of the actor ID (2 bytes), the ID in UTF-8, and the sequence number (8 bytes).
 * LMDB sorts keys as unsigned bytes, so numbers are big-endian and the sequence's sign bit is
 * flipped, which puts -1 before 0. The length keeps each actor's keys together, whatever its ID.
 * <p>
 * Stores written by older versions also hold text keys, such as {@code actor:a:seq:10}. They sort as
 * text, so sequence 10 came before 9 and entries were overwritten. See {@link #legacySequence}.
 */
final class LmdbKeys {

    private final byte[] prefix;
    private final byte[] legacyPrefix;

    /**
     * @param actorId    the actor
     * @param legacyKind what older versions put between the ID and the number: "seq" or "snapshot"
     */
    LmdbKeys(String actorId, String legacyKind) {
        byte[] id = actorId.getBytes(UTF_8);
        this.prefix = ByteBuffer.allocate(Short.BYTES + id.length).putShort((short) id.length).put(id).array();
        this.legacyPrefix = ("actor:" + actorId + ":" + legacyKind + ":").getBytes(UTF_8);
    }

    ByteBuffer key(long sequence) {
        return ByteBuffer.allocateDirect(prefix.length + Long.BYTES)
                .put(prefix).putLong(sequence ^ Long.MIN_VALUE).flip();
    }

    /** Moves to this actor's first record at or after the sequence. Returns false if there is none. */
    boolean seekAtOrAfter(Cursor<ByteBuffer> cursor, long sequence) {
        return cursor.get(key(sequence), GetOp.MDB_SET_RANGE) && isOwn(cursor);
    }

    /** Moves to this actor's last record at or before the sequence. Returns false if there is none. */
    boolean seekAtOrBefore(Cursor<ByteBuffer> cursor, long sequence) {
        if (cursor.get(key(sequence), GetOp.MDB_SET_RANGE)) {
            if (isOwn(cursor) && sequence(cursor) == sequence) {
                return true;
            }
            return cursor.prev() && isOwn(cursor);
        }
        return cursor.last() && isOwn(cursor);
    }

    /** Whether the record at the cursor belongs to this actor. */
    boolean isOwn(Cursor<ByteBuffer> cursor) {
        byte[] key = bytes(cursor.key());
        return key.length == prefix.length + Long.BYTES && startsWith(key, prefix);
    }

    /** The sequence number of the record at the cursor, which must be this actor's. */
    long sequence(Cursor<ByteBuffer> cursor) {
        return ByteBuffer.wrap(bytes(cursor.key())).getLong(prefix.length) ^ Long.MIN_VALUE;
    }

    /** Moves to where this actor's records from older versions start, if there are any. */
    boolean seekLegacy(Cursor<ByteBuffer> cursor) {
        ByteBuffer key = ByteBuffer.allocateDirect(legacyPrefix.length).put(legacyPrefix).flip();
        return cursor.get(key, GetOp.MDB_SET_RANGE) && isInLegacyRange(cursor);
    }

    /** Whether the cursor is still where this actor's records from older versions can be. */
    boolean isInLegacyRange(Cursor<ByteBuffer> cursor) {
        return startsWith(bytes(cursor.key()), legacyPrefix);
    }

    /**
     * The sequence number of an older version's record at the cursor, or null if it is another
     * actor's (one whose ID starts with this ID and ":seq:", for example).
     */
    Long legacySequence(Cursor<ByteBuffer> cursor) {
        byte[] key = bytes(cursor.key());
        try {
            return Long.valueOf(new String(key, legacyPrefix.length, key.length - legacyPrefix.length, UTF_8));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static byte[] bytes(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.remaining()];
        buffer.duplicate().get(bytes);
        return bytes;
    }

    private static boolean startsWith(byte[] key, byte[] start) {
        return key.length >= start.length && Arrays.equals(key, 0, start.length, start, 0, start.length);
    }
}

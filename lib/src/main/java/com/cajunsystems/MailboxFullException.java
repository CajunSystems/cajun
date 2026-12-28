package com.cajunsystems;

/**
 * Thrown to the sender when a message could not be delivered because the target actor's mailbox
 * stayed full.
 */
public class MailboxFullException extends RuntimeException {

    private final String actorId;

    /**
     * Creates a new MailboxFullException.
     *
     * @param actorId The ID of the actor whose mailbox is full
     * @param reason  Why the sender stopped waiting for space
     */
    public MailboxFullException(String actorId, String reason) {
        super("Message to actor " + actorId + " was not delivered: mailbox full, " + reason);
        this.actorId = actorId;
    }

    /**
     * Gets the ID of the actor whose mailbox is full.
     *
     * @return The actor ID
     */
    public String getActorId() {
        return actorId;
    }
}

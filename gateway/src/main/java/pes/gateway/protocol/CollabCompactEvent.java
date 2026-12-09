package pes.gateway.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Asks one client to send a collab.snapshot so the room history can be compacted. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CollabCompactEvent extends ServerEvent {
    private String roomId;
    private Long seq;

    public CollabCompactEvent() {
        super("collab.compact");
    }

    public CollabCompactEvent(String roomId) {
        super("collab.compact");
        this.roomId = roomId;
    }

    public CollabCompactEvent(String roomId, long seq) {
        this(roomId);
        this.seq = seq;
    }

    /**
     * Every stored update with a smaller sequence number was delivered to (or sent by) the
     * recipient before this event, so it may use this as the snapshot's baseSeq.
     */
    public Long getSeq() {
        return seq;
    }

    public void setSeq(Long seq) {
        this.seq = seq;
    }

    public String getRoomId() {
        return roomId;
    }

    public void setRoomId(String roomId) {
        this.roomId = roomId;
    }
}

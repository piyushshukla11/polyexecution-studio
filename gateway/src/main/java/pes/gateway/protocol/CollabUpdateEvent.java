package pes.gateway.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class CollabUpdateEvent extends ServerEvent {
    private String roomId;
    private String update;
    private Long seq;

    public CollabUpdateEvent() {
        super("collab.update");
    }

    public CollabUpdateEvent(String roomId, String update) {
        super("collab.update");
        this.roomId = roomId;
        this.update = update;
    }

    public CollabUpdateEvent(String roomId, String update, long seq) {
        this(roomId, update);
        this.seq = seq;
    }

    /** History sequence number of this update; clients echo the highest seen as baseSeq when compacting. */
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

    public String getUpdate() {
        return update;
    }

    public void setUpdate(String update) {
        this.update = update;
    }
}

package pes.gateway.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Tells the room that compaction freed history space and editing may resume. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CollabUnlockedEvent extends ServerEvent {
    private String roomId;

    public CollabUnlockedEvent() {
        super("collab.unlocked");
    }

    public CollabUnlockedEvent(String roomId) {
        super("collab.unlocked");
        this.roomId = roomId;
    }

    public String getRoomId() {
        return roomId;
    }

    public void setRoomId(String roomId) {
        this.roomId = roomId;
    }
}

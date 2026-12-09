package pes.gateway.websocket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import pes.execution.v1.ExecuteRequest;
import pes.execution.v1.ExecuteResponse;
import pes.execution.v1.ExecutionStage;
import pes.gateway.config.GatewayProperties;
import pes.gateway.protocol.*;
import pes.gateway.service.*;

import java.util.List;
import java.util.concurrent.CompletionException;

@Component
public class GatewayWebSocketHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(GatewayWebSocketHandler.class);

    private final ObjectMapper objectMapper;
    private final RoomManager roomManager;
    private final RequestValidator validator;
    private final WorkerClient workerClient;
    private final GatewayProperties properties;

    public GatewayWebSocketHandler(
        ObjectMapper objectMapper,
        RoomManager roomManager,
        RequestValidator validator,
        WorkerClient workerClient,
        GatewayProperties properties
    ) {
        this.objectMapper = objectMapper;
        this.roomManager = roomManager;
        this.validator = validator;
        this.workerClient = workerClient;
        this.properties = properties;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        log.info("WebSocket connected: sessionId={}", session.getId());
        roomManager.registerSession(session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String payload = message.getPayload();
        if (message.getPayloadLength() > properties.getMaxMessageBytes()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("MESSAGE_TOO_LARGE", "Message payload exceeds allowed limit"));
            return;
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (Exception e) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("MALFORMED_JSON", "Message is not valid JSON"));
            return;
        }

        JsonNode typeNode = root.get("type");
        if (typeNode == null || !typeNode.isTextual() || typeNode.asText().isBlank()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("INVALID_MESSAGE_TYPE", "Message 'type' field is required"));
            return;
        }

        String type = typeNode.asText().trim();
        switch (type) {
            case "room.join" -> handleRoomJoin(session, root);
            case "room.leave" -> handleRoomLeave(session, root);
            case "run" -> handleRun(session, root);
            case "collab.sync" -> handleCollabSync(session);
            case "collab.update" -> handleCollabUpdate(session, root);
            case "collab.snapshot" -> handleCollabSnapshot(session, root);
            case "collab.awareness" -> handleCollabAwareness(session, root);
            default -> roomManager.sendToSession(session.getId(),
                new ErrorEvent("UNKNOWN_MESSAGE_TYPE", "Unknown message type: " + type));
        }
    }

    private void handleRoomJoin(WebSocketSession session, JsonNode root) {
        RoomJoinMessage joinMsg;
        try {
            joinMsg = objectMapper.treeToValue(root, RoomJoinMessage.class);
        } catch (Exception e) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("BAD_REQUEST", "Failed to parse room.join message"));
            return;
        }

        String roomId = joinMsg.getRoomId();
        if (!validator.isValidId(roomId)) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("INVALID_ROOM_ID", "Room ID must match ^[a-zA-Z0-9_-]{1,64}$"));
            return;
        }

        RoomManager.JoinResult result = roomManager.joinRoom(roomId, session.getId());
        if (!result.success()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent(result.reason(), result.message()));
            return;
        }

        RoomJoinedEvent joinedEvent = new RoomJoinedEvent(roomId, session.getId(), result.members(), result.assignedUser());
        roomManager.sendToSession(session.getId(), joinedEvent);

        RoomPeerJoinedEvent peerJoinedEvent = new RoomPeerJoinedEvent(roomId, session.getId(), result.members(), result.assignedUser());
        roomManager.broadcastToRoomExcept(roomId, session.getId(), peerJoinedEvent);
    }

    private void handleRoomLeave(WebSocketSession session, JsonNode root) {
        RoomLeaveMessage leaveMsg;
        try {
            leaveMsg = objectMapper.treeToValue(root, RoomLeaveMessage.class);
        } catch (Exception e) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("BAD_REQUEST", "Failed to parse room.leave message"));
            return;
        }

        String roomId = leaveMsg.getRoomId();
        if (roomId == null || roomId.isBlank()) {
            roomId = roomManager.getRoomForSession(session.getId());
        }

        if (roomId == null || !roomManager.isSessionInRoom(roomId, session.getId())) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("NOT_IN_ROOM", "Session is not a member of room " + (roomId != null ? roomId : "")));
            return;
        }

        roomManager.leaveRoom(roomId, session.getId());
        roomManager.broadcastToRoom(roomId, new RoomLeftEvent(roomId, session.getId()));
    }

    private void handleCollabSync(WebSocketSession session) {
        String roomId = roomManager.getRoomForSession(session.getId());
        if (roomId == null) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("NOT_IN_ROOM", "Session is not a member of any room"));
            return;
        }

        if (!roomManager.checkCollabSyncRateLimit(roomId, session.getId())) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("RATE_LIMIT_EXCEEDED", "Collab sync rate limit exceeded for session"));
            return;
        }

        boolean isFull = roomManager.sendCollabSync(roomId, session.getId());
        if (isFull) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("COLLAB_HISTORY_FULL", "Room collaboration history limit reached. Editing has been locked."));
        }
    }

    private void handleCollabUpdate(WebSocketSession session, JsonNode root) {
        String roomId = roomManager.getRoomForSession(session.getId());
        if (roomId == null) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("NOT_IN_ROOM", "Session is not a member of any room"));
            return;
        }

        JsonNode updateNode = root.get("update");
        if (updateNode == null || !updateNode.isTextual() || updateNode.asText().isBlank()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("BAD_REQUEST", "Field 'update' is required and must be non-empty base64 string"));
            return;
        }

        String update = updateNode.asText();
        if (update.length() > properties.getMaxCollabUpdateBytes()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("MESSAGE_TOO_LARGE", "Collaboration update exceeds allowed limit"));
            return;
        }

        long now = System.currentTimeMillis();
        if (!roomManager.checkCollabUpdateRateLimit(roomId, session.getId(), now)) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("RATE_LIMITED", "Collaboration message rate limit exceeded"));
            return;
        }

        // Store and relay to all other members in the room (strictly excluding sender), in sequence order
        RoomManager.CollabRelayResult relayed = roomManager.relayCollabUpdate(roomId, session.getId(), update);
        if (relayed == RoomManager.CollabRelayResult.NOT_IN_ROOM) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("NOT_IN_ROOM", "Session is not a member of any room"));
            return;
        }
        if (relayed == RoomManager.CollabRelayResult.HISTORY_FULL) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("COLLAB_HISTORY_FULL", "Room collaboration history limit reached. Editing has been locked."));
            return;
        }

        // If this update was the one that filled the history cap, notify entire room to lock editing
        if (roomManager.isCollabHistoryFull(roomId)) {
            roomManager.broadcastToRoom(roomId,
                new ErrorEvent("COLLAB_HISTORY_FULL", "Room collaboration history limit reached. Editing has been locked."));
        }
    }

    private void handleCollabSnapshot(WebSocketSession session, JsonNode root) {
        String roomId = roomManager.getRoomForSession(session.getId());
        if (roomId == null) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("NOT_IN_ROOM", "Session is not a member of any room"));
            return;
        }

        JsonNode snapshotNode = root.get("snapshot");
        JsonNode baseSeqNode = root.get("baseSeq");
        if (snapshotNode == null || !snapshotNode.isTextual() || snapshotNode.asText().isBlank()
            || baseSeqNode == null || !baseSeqNode.canConvertToLong()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("BAD_REQUEST", "Fields 'snapshot' (base64 string) and 'baseSeq' (integer) are required"));
            return;
        }

        if (!roomManager.checkCollabUpdateRateLimit(roomId, session.getId(), System.currentTimeMillis())) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("RATE_LIMITED", "Collaboration message rate limit exceeded"));
            return;
        }

        Room.CompactResult result = roomManager.compactCollabHistory(
            roomId, session.getId(), snapshotNode.asText(), baseSeqNode.asLong());
        if (result == Room.CompactResult.INVALID) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("BAD_REQUEST", "Collaboration snapshot rejected"));
        }
    }

    private void handleCollabAwareness(WebSocketSession session, JsonNode root) {
        String roomId = roomManager.getRoomForSession(session.getId());
        if (roomId == null) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("NOT_IN_ROOM", "Session is not a member of any room"));
            return;
        }

        JsonNode awarenessNode = root.get("awareness");
        if (awarenessNode == null || !awarenessNode.isTextual() || awarenessNode.asText().isBlank()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("BAD_REQUEST", "Field 'awareness' is required and must be non-empty base64 string"));
            return;
        }

        String awareness = awarenessNode.asText();
        if (awareness.length() > properties.getMaxAwarenessBytes()) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("MESSAGE_TOO_LARGE", "Awareness update exceeds allowed limit"));
            return;
        }

        long now = System.currentTimeMillis();
        if (!roomManager.checkCollabAwarenessRateLimit(roomId, session.getId(), now)) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("RATE_LIMITED", "Collaboration awareness rate limit exceeded"));
            return;
        }

        // Ephemeral awareness: NOT stored in durable room update history
        // Relay to other members in room with server-verified senderSessionId and assignedUser
        AssignedUserDto assignedUser = roomManager.getAssignedUser(session.getId());
        CollabAwarenessEvent event = new CollabAwarenessEvent(roomId, session.getId(), awareness, assignedUser);
        roomManager.broadcastToRoomExcept(roomId, session.getId(), event);
    }

    private void handleRun(WebSocketSession session, JsonNode root) {
        RunMessage runMsg;
        try {
            runMsg = objectMapper.treeToValue(root, RunMessage.class);
        } catch (Exception e) {
            roomManager.sendToSession(session.getId(),
                new ErrorEvent("BAD_REQUEST", "Failed to parse run message: " + e.getMessage()));
            return;
        }

        ValidationResult valResult = validator.validateRunRequest(runMsg);
        if (!valResult.valid()) {
            String roomId = runMsg.getRoomId();
            String reqId = runMsg.getRequestId() != null ? runMsg.getRequestId() : "unknown";
            RunRejectedEvent rejected = new RunRejectedEvent(roomId, reqId, valResult.reason(), valResult.message());
            if (roomId != null && roomManager.isSessionInRoom(roomId, session.getId())) {
                roomManager.broadcastToRoom(roomId, rejected);
            } else {
                roomManager.sendToSession(session.getId(), rejected);
            }
            return;
        }

        String roomId = runMsg.getRoomId();
        String requestId = runMsg.getRequestId();

        if (!roomManager.isSessionInRoom(roomId, session.getId())) {
            roomManager.sendToSession(session.getId(),
                new RunRejectedEvent(roomId, requestId, "NOT_IN_ROOM", "Session must join room before submitting run"));
            return;
        }

        long requestedMemoryMb = 64L;
        if (valResult.protoLimits() != null && valResult.protoLimits().getMemoryMb() > 0) {
            requestedMemoryMb = valResult.protoLimits().getMemoryMb();
        }
        long effectiveMemoryMb = computeEffectiveMemoryMb(runMsg.getLanguage(), requestedMemoryMb);

        AcquireRunResult acquireResult = roomManager.tryAcquireRun(roomId, session.getId(), requestId, effectiveMemoryMb);
        if (acquireResult != AcquireRunResult.ACQUIRED) {
            String message = switch (acquireResult) {
                case ROOM_RUN_IN_PROGRESS -> "Another execution is currently in progress for room " + roomId;
                case GLOBAL_CONCURRENCY_LIMIT_REACHED -> "Global execution concurrency limit reached; try again shortly";
                case GLOBAL_MEMORY_LIMIT_REACHED -> "Global aggregate memory budget reached; try again shortly";
                case RATE_LIMITED -> "Execution rate limit exceeded for room " + roomId;
                case NOT_IN_ROOM -> "Session is not a member of room " + roomId;
                default -> "Execution request rejected: " + acquireResult.name();
            };
            roomManager.broadcastToRoom(roomId,
                new RunRejectedEvent(roomId, requestId, acquireResult.name(), message));
            return;
        }

        // Emit truthful run.accepted event
        roomManager.broadcastToRoom(roomId,
            new RunAcceptedEvent(roomId, requestId, runMsg.getLanguage().toLowerCase()));

        ExecuteRequest protoRequest = ExecuteRequest.newBuilder()
            .setJobId(requestId)
            .setLanguage(valResult.protoLanguage())
            .setSourceCode(runMsg.getSourceCode())
            .setStdin(runMsg.getStdin() != null ? runMsg.getStdin() : "")
            .setLimits(valResult.protoLimits())
            .build();

        workerClient.executeWithProgressAsync(protoRequest, stage -> {
            if (stage != ExecutionStage.STAGE_UNSPECIFIED && stage != ExecutionStage.UNRECOGNIZED) {
                String stageName = stage.name().replace("STAGE_", "");
                roomManager.broadcastToRoom(roomId, new RunProgressEvent(roomId, requestId, stageName));
            }
        })
            .whenComplete((response, throwable) -> {
                try {
                    if (throwable != null) {
                        handleExecutionError(roomId, requestId, throwable);
                    } else {
                        handleExecutionSuccess(roomId, requestId, response);
                    }
                } finally {
                    roomManager.releaseRun(roomId, requestId);
                }
            });
    }

    /**
     * Peak physical memory (cgroup memory.max) a run can use across its compile and run steps.
     * Mirrors the worker's memory policy (ExecutionPipeline companion constants): compile steps
     * have fixed ceilings and managed runtimes run with at least 128 MiB. Address-space limits
     * (RLIMIT_AS) are deliberately not counted: they are virtual reservations, not real memory.
     */
    public static long computeEffectiveMemoryMb(String language, long requestedMemoryMb) {
        long base = requestedMemoryMb > 0 ? requestedMemoryMb : 64L;
        if (language == null) {
            return Math.max(512L, base);
        }
        String lang = language.trim().toLowerCase();
        return switch (lang) {
            case "c" -> Math.max(256L, base);
            case "python" -> Math.max(128L, base);
            case "java" -> Math.max(256L, Math.max(128L, base));
            case "kotlin" -> Math.max(512L, Math.max(128L, base));
            case "node", "nodejs", "javascript" -> Math.max(128L, base);
            default -> Math.max(512L, base);
        };
    }

    private void handleExecutionSuccess(String roomId, String requestId, ExecuteResponse response) {
        RunCompletedEvent completedEvent = new RunCompletedEvent(
            roomId,
            requestId,
            response.getStatus().name(),
            response.getStdout(),
            response.getStderr(),
            response.getExitCode(),
            response.getSignal(),
            response.getWallMs(),
            response.getCpuMs(),
            response.getPeakMemoryKb()
        );
        roomManager.broadcastToRoom(roomId, completedEvent);
    }

    private void handleExecutionError(String roomId, String requestId, Throwable throwable) {
        Throwable cause = (throwable instanceof CompletionException && throwable.getCause() != null)
            ? throwable.getCause()
            : throwable;

        String status = "SANDBOX_ERROR";
        String errorMsg = "Execution failed: " + cause.getMessage();

        if (cause instanceof StatusRuntimeException sre) {
            Status.Code code = sre.getStatus().getCode();
            if (code == Status.Code.UNAVAILABLE) {
                errorMsg = "Worker execution service is unavailable";
            } else if (code == Status.Code.DEADLINE_EXCEEDED) {
                status = "TIMEOUT";
                errorMsg = "Execution deadline exceeded by gateway";
            }
        }

        RunCompletedEvent completedEvent = new RunCompletedEvent(
            roomId,
            requestId,
            status,
            "",
            errorMsg,
            -1,
            0,
            0L,
            0L,
            0L
        );
        roomManager.broadcastToRoom(roomId, completedEvent);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        log.info("WebSocket disconnected: sessionId={}, status={}", session.getId(), status);
        String roomId = roomManager.handleDisconnect(session.getId());
        if (roomId != null) {
            roomManager.broadcastToRoom(roomId, new RoomLeftEvent(roomId, session.getId()));
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("WebSocket transport error for session {}: {}", session.getId(), exception.getMessage());
    }
}

package com.convo.backend.signalling.websocket;

import com.convo.backend.auth.entity.User;
import com.convo.backend.auth.repository.UserRepository;
import com.convo.backend.auth.service.JwtService;
import com.convo.backend.signalling.dto.SignalingMessageRequest;
import com.convo.backend.signalling.service.MeetingLifecycleService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.SessionLimitExceededException;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import java.io.IOException;

@Component
public class SignalingHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(SignalingHandler.class);

    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private static final int SEND_BUFFER_SIZE_BYTES = 1024 * 1024;
    // Largest message a client may send. The servlet container's default is
    // 8 KiB, and a larger message closes the socket (1009); a browser's SDP
    // offer can come close to that, and a long chat message exceeds it.
    private static final int MAX_TEXT_MESSAGE_BYTES = 64 * 1024;

    // Map roomId -> set of sessions in that room
    private final Map<String, Set<WebSocketSession>> rooms = new ConcurrentHashMap<>();
    // Map session -> roomId for tracking which room each session belongs to
    private final Map<WebSocketSession, String> sessionToRoom = new ConcurrentHashMap<>();
    // Map session -> authenticated userId
    private final Map<WebSocketSession, UUID> sessionToUserId = new ConcurrentHashMap<>();
    // Map session -> authenticated user's display name. Stamped onto every
    // relayed message (fromName) so a client can't claim someone else's name.
    private final Map<WebSocketSession, String> sessionToDisplayName = new ConcurrentHashMap<>();
    // Map raw session -> decorated session for thread-safe buffered outbound sends
    private final Map<WebSocketSession, ConcurrentWebSocketSessionDecorator> outboundSessions = new ConcurrentHashMap<>();
    // Map not-yet-authenticated session -> the task that closes it if no
    // valid auth message arrives in time
    private final Map<WebSocketSession, ScheduledFuture<?>> authDeadlines = new ConcurrentHashMap<>();
    private final ScheduledExecutorService authTimer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "ws-auth-timeout");
        thread.setDaemon(true);
        return thread;
    });

    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final MeetingLifecycleService meetingLifecycleService;
    private final ObjectMapper objectMapper;
    private final long authTimeoutMs;

    public SignalingHandler(
            JwtService jwtService,
            UserRepository userRepository,
            MeetingLifecycleService meetingLifecycleService,
            ObjectMapper objectMapper,
            @Value("${signalling.auth-timeout-ms:10000}") long authTimeoutMs) {
        this.jwtService = jwtService;
        this.userRepository = userRepository;
        this.meetingLifecycleService = meetingLifecycleService;
        this.objectMapper = objectMapper;
        this.authTimeoutMs = authTimeoutMs;
    }

    @PreDestroy
    void stopAuthTimer() {
        authTimer.shutdownNow();
    }

    private ConcurrentWebSocketSessionDecorator getOutboundSession(WebSocketSession session) {
        return outboundSessions.computeIfAbsent(session,
                s -> new ConcurrentWebSocketSessionDecorator(s, SEND_TIME_LIMIT_MS, SEND_BUFFER_SIZE_BYTES));
    }

    private boolean sendToSession(
            WebSocketSession targetSession,
            Object payload) {
        // Check if session is still open before attempting to send
        if (!targetSession.isOpen()) {
            log.debug("Session already closed, skipping send sessionId={}", targetSession.getId());
            return false;
        }

        try {
            ConcurrentWebSocketSessionDecorator outboundSession = getOutboundSession(targetSession);
            outboundSession.sendMessage(new TextMessage(objectMapper.writeValueAsString(payload)));
            return true;
        } catch (SessionLimitExceededException e) {
            log.warn("Session limit exceeded while sending sessionId={} reason={}", targetSession.getId(), e.getMessage());
        } catch (Exception e) {
            log.warn("Send failed for sessionId={} exception={} message={}", targetSession.getId(), e.getClass().getSimpleName(), e.getMessage());
        }

        return false;
    }

    // A socket may start or join a room only if its user entered that meeting
    // through POST /meeting-entry, where the REST layer decides who may start
    // a meeting and that a joined meeting exists. Anyone else gets
    // room-not-found, which doesn't reveal whether the meeting exists. A
    // socket is in one room at a time: moving to another room leaves the
    // first, which would otherwise keep a ghost peer after the socket closed.
    private boolean admitToRoom(WebSocketSession session, String roomId, UUID userId) {
        if (!meetingLifecycleService.hasEntered(roomId, userId)) {
            sendToSession(session, Map.of("type", "room-not-found"));
            log.info("Refused room {} to user {}: no meeting entry", roomId, userId);
            return false;
        }

        String previousRoom = sessionToRoom.get(session);
        if (previousRoom != null && !previousRoom.equals(roomId)) {
            removePeerFromRoom(session, previousRoom);
            sessionToRoom.remove(session);
            meetingLifecycleService.handleMeetingLeave(previousRoom, userId);
        }
        return true;
    }

    // The client authenticates with its first message, {"type":"auth",
    // "token":...}, not with a token in the socket's URL, where proxy and
    // server access logs would record it. Until then the socket can do
    // nothing, and it is closed if the token doesn't arrive in time.
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.setTextMessageSizeLimit(MAX_TEXT_MESSAGE_BYTES);
        authDeadlines.put(session, authTimer.schedule(
                () -> closeUnauthenticated(session, "Authentication timed out"),
                authTimeoutMs, TimeUnit.MILLISECONDS));
    }

    private void closeUnauthenticated(WebSocketSession session, String reason) {
        authDeadlines.remove(session);
        if (!session.isOpen() || sessionToUserId.containsKey(session)) {
            return;
        }
        try {
            session.close(CloseStatus.POLICY_VIOLATION.withReason(reason));
        } catch (IOException e) {
            log.debug("Closing unauthenticated session {} failed", session.getId(), e);
        }
    }

    private void authenticate(WebSocketSession session, SignalingMessageRequest data) throws IOException {
        ScheduledFuture<?> deadline = authDeadlines.remove(session);
        if (deadline != null) {
            deadline.cancel(false);
        }

        String token = data != null && "auth".equals(data.type()) ? data.token() : null;
        if (token == null || token.isBlank()) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Missing token"));
            return;
        }

        try {
            String email = jwtService.extractEmail(token);
            Optional<User> userOptional = userRepository.findByEmailIgnoreCase(email);

            if (userOptional.isEmpty() || !jwtService.isTokenValid(token, userOptional.get())) {
                session.close(CloseStatus.POLICY_VIOLATION.withReason("Invalid token"));
                return;
            }

            sessionToUserId.put(session, userOptional.get().getId());
            String displayName = userOptional.get().getDisplayName();
            sessionToDisplayName.put(session, displayName != null ? displayName : "");
            log.info("WebSocket authenticated for user {}", userOptional.get().getId());
        } catch (Exception e) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Token validation failed"));
        }
    }

    @Override
    public void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        // Nothing may escape this method: Spring would close the socket and
        // log it at ERROR. So a malformed message is ignored, and anything
        // unexpected is logged by session id before closing the socket. No
        // message is ever logged, since the first one carries the token.
        boolean authenticated = sessionToUserId.containsKey(session);
        SignalingMessageRequest data;
        try {
            data = objectMapper.readValue(message.getPayload(), SignalingMessageRequest.class);
        } catch (JacksonException e) {
            if (!authenticated) {
                closeUnauthenticated(session, "Expected an auth message");
                return;
            }
            log.warn("Ignoring malformed signalling message from session {}", session.getId());
            return;
        }
        if (!authenticated) {
            authenticate(session, data);
            return;
        }
        if (data == null || data.type() == null || data.roomId() == null) {
            log.warn("Ignoring signalling message without a type or roomId from session {}", session.getId());
            return;
        }

        try {
            dispatch(session, data);
        } catch (Exception e) {
            log.error("Failed to handle '{}' from session {}", data.type(), session.getId(), e);
            try {
                session.close(CloseStatus.SERVER_ERROR);
            } catch (IOException closeError) {
                log.debug("Closing session {} failed", session.getId(), closeError);
            }
        }
    }

    private void dispatch(WebSocketSession session, SignalingMessageRequest data) throws Exception {
        String type = data.type();
        String roomId = data.roomId();

        UUID currentUserId = sessionToUserId.get(session);
        if (currentUserId == null) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Unauthenticated websocket session"));
            return;
        }

        String senderId = session.getId();
        // The sender's identity as authenticated at connect time. Relayed
        // messages carry these alongside `from`, so recipients never have to
        // trust a userId or name the sender put in its own payload.
        String senderUserId = currentUserId.toString();
        String senderName = sessionToDisplayName.getOrDefault(session, "");

        switch (type) {
            case "start" -> {
                if (!admitToRoom(session, roomId, currentUserId)) {
                    break;
                }
                synchronized (rooms) {
                    if (rooms.containsKey(roomId)) {
                        Map<String, Object> errorMsg = Map.of(
                                "type", "room-already-exists");
                        sendToSession(session, errorMsg);
                        log.info("Start failed: room {} already exists", roomId);
                    } else {
                        Set<WebSocketSession> newRoom = new CopyOnWriteArraySet<>();
                        newRoom.add(session);
                        rooms.put(roomId, newRoom);
                        // Store peerId mapping
                        sessionToRoom.put(session, roomId);

                        // Tell the creator its own peer id so it can run the
                        // deterministic-initiator rule (smaller id offers) when
                        // reconciling connections later on.
                        Map<String, Object> selfMsg = Map.of(
                                "type", "room-created",
                                "selfId", senderId);
                        sendToSession(session, selfMsg);

                        log.info("Room {} created by peer {} (total peers: 1)", roomId, senderId);
                    }
                }
            }

            case "join" -> {
                if (!admitToRoom(session, roomId, currentUserId)) {
                    break;
                }
                synchronized (rooms) {
                    // The meeting exists and this user entered it, so a room
                    // that isn't open (everyone left, or the server restarted)
                    // is re-opened rather than refused.
                    Set<WebSocketSession> roomSessions =
                            rooms.computeIfAbsent(roomId, id -> new CopyOnWriteArraySet<>());

                    if (roomSessions.contains(session)) {
                        log.debug("Peer {} already in room {}, skipping duplicate join", senderId, roomId);
                    } else {
                        roomSessions.add(session);
                        sessionToRoom.put(session, roomId);
                    }

                    log.info("Peer {} joined room {} (total peers in room: {})", senderId, roomId, roomSessions.size());
                    
                    java.util.List<Map<String, Object>> existingPeers = new java.util.ArrayList<>();
                    for (WebSocketSession s : roomSessions) {
                        if (!s.equals(session) && s.isOpen()) {
                            Map<String, Object> newPeerMsg = Map.of(
                                    "type", "peer-joined",
                                    "peerId", senderId,
                                    "userId", currentUserId.toString());
                            sendToSession(s, newPeerMsg);

                            UUID peerUserId = sessionToUserId.get(s);
                            existingPeers.add(Map.of(
                                    "peerId", s.getId(),
                                    "userId", peerUserId != null ? peerUserId.toString() : ""));
                        }
                    }
                    
                    Map<String, Object> rosterMsg = Map.of(
                            "type", "existing-peers",
                            "selfId", senderId,
                            "peers", existingPeers);
                    sendToSession(session, rosterMsg);

                    log.info("Peer {} ready for peers in room {} (total peers in room: {})", senderId, roomId, roomSessions.size());
                }
            }

            case "offer", "answer", "ice", "video-state", "audio-state", "request-offer" -> {
                String recipientId = data.to();
                Set<WebSocketSession> sessions = rooms.get(roomId);

                if (sessions != null) {
                    // Verify sender is actually in the room
                    if (!sessions.contains(session)) {
                        log.warn("Sender {} not in room {}", senderId, roomId);
                        break;
                    }

                    if (recipientId != null) {
                        // Send to specific peer
                        for (WebSocketSession s : sessions) {
                            String sId = s.getId();
                            if (sId.equals(recipientId) && !s.equals(session)) {
                                // request-offer carries no payload; Map.of rejects
                                // null values, so fall back to an empty map.
                                Object msgPayload = data.payload() != null ? data.payload() : Map.of();
                                Map<String, Object> routedMsg = Map.of(
                                        "type", type,
                                        "from", senderId,
                                        "fromUserId", senderUserId,
                                        "fromName", senderName,
                                        "payload", msgPayload);
                                if (sendToSession(s, routedMsg)) {
                                    log.debug("Routed {} from {} to {}", type, senderId, recipientId);
                                }
                                break;
                            }
                        }
                    } else {
                        // Broadcast to all other peers
                        for (WebSocketSession s : sessions) {
                            if (!s.equals(session) && s.isOpen()) {
                                Object msgPayload = data.payload() != null ? data.payload() : Map.of();
                                Map<String, Object> broadcastMsg = Map.of(
                                        "type", type,
                                        "from", senderId,
                                        "fromUserId", senderUserId,
                                        "fromName", senderName,
                                        "payload", msgPayload);
                                sendToSession(s, broadcastMsg);
                            }
                        }
                    }
                } else {
                    log.warn("Room {} not found for {} from {}", roomId, type, senderId);
                }
            }
            
            case "chat" -> {
                Set<WebSocketSession> sessions = rooms.get(roomId);
                // Same rule as the relay above: only a member of the room may
                // post into it.
                if (sessions != null && !sessions.contains(session)) {
                    log.warn("Chat sender {} not in room {}", senderId, roomId);
                    break;
                }
                if (sessions != null) {
                    String to = data.to();
                    boolean isDm = to != null && !to.equals("__everyone__");

                    for (WebSocketSession s : sessions) {
                        if (s.equals(session))
                            continue;
                        if (!s.isOpen())
                            continue;

                        if (isDm && !s.getId().equals(to))
                            continue;

                        Map<String, Object> chatMsg = Map.of(
                                "type", "chat",
                                "from", senderId,
                                "fromName", senderName,
                                // ↓ recipient sees "__dm__" so frontend knows it's a DM to them
                                "to", isDm ? "__dm__" : "__everyone__",
                                "text", data.text() != null ? data.text() : "",
                                "time", data.time() != null ? data.time() : System.currentTimeMillis());
                        sendToSession(s, chatMsg);
                    }
                }
            }

            case "leave" -> {
                removePeerFromRoom(session, roomId);
            }

            default -> log.warn("Unknown message type: {}", type);
        }
    }

    // Removes a session from its room and broadcasts peer-left to whoever
    // remains. Called both from the explicit "leave" message (fast path,
    // fired the instant the user clicks Leave, while the socket is still
    // open) and from afterConnectionClosed (fallback for ungraceful
    // disconnects — tab close, network loss, etc). Idempotent: roomSessions
    // .remove() returns false on the second call for the same session, so a
    // "leave" message followed by the eventual afterConnectionClosed never
    // double-broadcasts.
    private void removePeerFromRoom(WebSocketSession session, String roomId) {
        if (roomId == null) {
            return;
        }

        String peerId = session.getId();

        synchronized (rooms) {
            Set<WebSocketSession> roomSessions = rooms.get(roomId);
            if (roomSessions == null) {
                return;
            }

            boolean wasRemoved = roomSessions.remove(session);
            if (!wasRemoved) {
                return;
            }

            log.info("Peer {} removed from room {}", peerId, roomId);

            // Clean up any other dead sessions in this room
            roomSessions.removeIf(s -> !s.isOpen());

            // Notify remaining peers that this peer left
            Map<String, Object> peerLeftMsg = Map.of(
                    "type", "peer-left",
                    "peerId", peerId);

            for (WebSocketSession remainingSession : roomSessions) {
                sendToSession(remainingSession, peerLeftMsg);
            }

            // Clean up empty rooms
            if (roomSessions.isEmpty()) {
                rooms.remove(roomId);
                log.info("Room {} is now empty and has been removed", roomId);
            } else {
                log.info("Peer {} left room {} (remaining peers: {})", peerId, roomId, roomSessions.size());
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        // Get peerId BEFORE removing from map
        String roomId = sessionToRoom.get(session);
        UUID userId = sessionToUserId.get(session);

        try {
            removePeerFromRoom(session, roomId);

            if (roomId != null && userId != null) {
                meetingLifecycleService.handleMeetingLeave(roomId, userId);
            }
        } finally {
            // Always, even if recording the leave failed (e.g. the database was
            // unreachable) — otherwise every closed session leaks its entries.
            ScheduledFuture<?> deadline = authDeadlines.remove(session);
            if (deadline != null) {
                deadline.cancel(false);
            }
            sessionToRoom.remove(session);
            sessionToUserId.remove(session);
            sessionToDisplayName.remove(session);
            outboundSessions.remove(session);
        }

        log.info("Session {} fully disconnected", session.getId());
    }
}

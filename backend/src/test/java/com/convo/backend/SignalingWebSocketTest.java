package com.convo.backend;

import com.convo.backend.auth.dto.AuthResponse;
import com.convo.backend.auth.dto.SignupRequest;
import com.convo.backend.auth.service.AuthService;
import com.convo.backend.signalling.service.MeetingLifecycleService;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

// Real server on a random port, real WebSocket clients — exercises the
// /ws first-message auth and the signalling protocol exactly as browsers use
// it (see convo-frontend's useMeetingRoomSession.js).
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "signalling.auth-timeout-ms=" + SignalingWebSocketTest.AUTH_TIMEOUT_MS)
@ExtendWith(OutputCaptureExtension.class)
class SignalingWebSocketTest {

    private static final long TIMEOUT_S = 5;
    static final long AUTH_TIMEOUT_MS = 1000;
    // Client-side receive buffer, big enough for the large-message test (the
    // client container defaults to 8 KiB, like the server's did).
    private static final int CLIENT_BUFFER_BYTES = 128 * 1024;

    @LocalServerPort
    private int port;

    @Autowired
    private AuthService authService;

    @Autowired
    private MeetingLifecycleService meetingLifecycleService;

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<WebSocketSession> opened = new ArrayList<>();

    @AfterEach
    void closeAll() throws Exception {
        for (WebSocketSession s : opened) {
            if (s.isOpen()) {
                s.close();
            }
        }
    }

    /** Records every inbound message and how the connection closed. */
    private static final class Client extends TextWebSocketHandler {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        WebSocketSession session;

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) {
            messages.add(message.getPayload());
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            closed.complete(status);
        }
    }

    private AuthResponse newUser() {
        String email = "ws-" + UUID.randomUUID() + "@example.com";
        return authService.signup(new SignupRequest("Ws", "User", email, "secret123", "secret123"));
    }

    /** What the client does before opening the socket: POST /meeting-entry with "start" or "join". */
    private void enter(AuthResponse user, String command, String room) {
        meetingLifecycleService.makeMeetingEntry(command, room, user.user().id());
    }

    private Client connect(String query) throws Exception {
        Client client = new Client();
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        container.setDefaultMaxTextMessageBufferSize(CLIENT_BUFFER_BYTES);
        client.session = new StandardWebSocketClient(container)
                .execute(client, "ws://localhost:" + port + "/ws" + query)
                .get(TIMEOUT_S, TimeUnit.SECONDS);
        opened.add(client.session);
        return client;
    }

    /** Connects and authenticates the way the browser does: the token in the first message. */
    private Client connectAs(AuthResponse user) throws Exception {
        Client client = connect("");
        send(client, "{\"type\":\"auth\",\"token\":\"" + user.token() + "\"}");
        return client;
    }

    private void assertClosedForPolicy(Client client) throws Exception {
        CloseStatus status = client.closed.get(TIMEOUT_S, TimeUnit.SECONDS);
        assertEquals(CloseStatus.POLICY_VIOLATION.getCode(), status.getCode());
    }

    private void send(Client client, String json) throws Exception {
        client.session.sendMessage(new TextMessage(json));
    }

    /** Next message of the given type, skipping any others. */
    private JsonNode next(Client client, String type) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S);
        while (System.nanoTime() < deadline) {
            String raw = client.messages.poll(100, TimeUnit.MILLISECONDS);
            if (raw == null) {
                continue;
            }
            JsonNode node = mapper.readTree(raw);
            if (type.equals(node.path("type").asString())) {
                return node;
            }
        }
        fail("no '" + type + "' message within " + TIMEOUT_S + "s");
        return null;
    }

    private static String room() {
        return "room-" + UUID.randomUUID().toString().substring(0, 8);
    }

    // ---- first-message auth --------------------------------------------------

    @Test
    void noAuthMessage_ConnectionClosedAfterTimeout() throws Exception {
        Client c = connect("");
        long start = System.nanoTime();
        assertClosedForPolicy(c);
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(AUTH_TIMEOUT_MS / 2),
                "closed by the deadline, not straight away");
    }

    @Test
    void invalidToken_ConnectionClosedWithPolicyViolation() throws Exception {
        Client c = connect("");
        send(c, "{\"type\":\"auth\",\"token\":\"not.a.jwt\"}");
        assertClosedForPolicy(c);
    }

    @Test
    void firstMessageNotAuth_ConnectionClosedWithPolicyViolation() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        enter(alice, "start", room);
        Client c = connect("");
        send(c, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        assertClosedForPolicy(c);
        assertTrue(c.messages.isEmpty(), "nothing is answered before authentication");
    }

    @Test
    void tokenInTheUrl_IsNotAccepted() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        enter(alice, "start", room);
        Client c = connect("?token=" + alice.token());
        send(c, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        assertClosedForPolicy(c);
        assertTrue(c.messages.isEmpty(), "a token in the URL must not authenticate the socket");
    }

    // ---- start / join / relay / leave ---------------------------------------

    @Test
    void start_RepliesRoomCreatedWithOwnPeerId() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        enter(alice, "start", room);
        Client a = connectAs(alice);
        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");

        JsonNode created = next(a, "room-created");
        assertFalse(created.path("selfId").asString().isEmpty());
    }

    @Test
    void start_SameRoomTwice_SecondGetsRoomAlreadyExists() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        AuthResponse bob = newUser();
        enter(alice, "start", room);
        enter(bob, "join", room);
        Client a = connectAs(alice);
        Client b = connectAs(bob);

        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(a, "room-created");
        send(b, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");

        next(b, "room-already-exists");
    }

    // ---- who may enter a room -------------------------------------------------

    @Test
    void join_WithoutMeetingEntry_GetsRoomNotFound_AndIsNotAnnounced() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        enter(alice, "start", room);
        Client a = connectAs(alice);
        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(a, "room-created");

        // Mallory skips POST /meeting-entry and goes straight to the socket.
        Client m = connectAs(newUser());
        send(m, "{\"type\":\"join\",\"roomId\":\"" + room + "\"}");

        next(m, "room-not-found");
        assertNull(a.messages.poll(1, TimeUnit.SECONDS), "the room must not hear of a peer it never admitted");
    }

    @Test
    void start_WithoutMeetingEntry_GetsRoomNotFound() throws Exception {
        Client m = connectAs(newUser());
        send(m, "{\"type\":\"start\",\"roomId\":\"" + room() + "\"}");

        next(m, "room-not-found");
    }

    @Test
    void joiningAnUnstartedCode_CannotSquatIt() throws Exception {
        String room = room();
        Client m = connectAs(newUser());
        send(m, "{\"type\":\"join\",\"roomId\":\"" + room + "\"}");
        next(m, "room-not-found");

        // The real host can still start the room under that code.
        AuthResponse host = newUser();
        enter(host, "start", room);
        Client h = connectAs(host);
        send(h, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(h, "room-created");
    }

    @Test
    void joiningASecondRoom_LeavesTheFirst() throws Exception {
        String first = room();
        String second = room();
        AuthResponse alice = newUser();
        AuthResponse bob = newUser();
        enter(alice, "start", first);
        enter(bob, "join", first);
        enter(bob, "start", second);
        Client a = connectAs(alice);
        Client b = connectAs(bob);

        send(a, "{\"type\":\"start\",\"roomId\":\"" + first + "\"}");
        next(a, "room-created");
        send(b, "{\"type\":\"join\",\"roomId\":\"" + first + "\"}");
        String bobPeerId = next(b, "existing-peers").path("selfId").asString();
        next(a, "peer-joined");

        // Same socket moves to another room: the first room is told it left.
        send(b, "{\"type\":\"start\",\"roomId\":\"" + second + "\"}");
        next(b, "room-created");
        assertEquals(bobPeerId, next(a, "peer-left").path("peerId").asString());
    }

    @Test
    void join_ExchangesRosterBothWays_ThenRelaysDirectedOfferAndPeerLeft() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        AuthResponse bob = newUser();
        enter(alice, "start", room);
        enter(bob, "join", room);
        Client a = connectAs(alice);
        Client b = connectAs(bob);

        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        String alicePeerId = next(a, "room-created").path("selfId").asString();

        send(b, "{\"type\":\"join\",\"roomId\":\"" + room + "\"}");

        // Joiner gets a roster of who's already there, with their user ids.
        JsonNode roster = next(b, "existing-peers");
        String bobPeerId = roster.path("selfId").asString();
        assertEquals(1, roster.path("peers").size());
        assertEquals(alicePeerId, roster.path("peers").get(0).path("peerId").asString());
        assertEquals(alice.user().id().toString(), roster.path("peers").get(0).path("userId").asString());

        // Existing member is told who joined — the authenticated user id,
        // not anything the client claimed.
        JsonNode joined = next(a, "peer-joined");
        assertEquals(bobPeerId, joined.path("peerId").asString());
        assertEquals(bob.user().id().toString(), joined.path("userId").asString());

        // Directed relay: only the addressed peer receives it, stamped with
        // the real sender id.
        send(a, "{\"type\":\"offer\",\"roomId\":\"" + room + "\",\"to\":\"" + bobPeerId + "\",\"payload\":{\"sdp\":\"x\"}}");
        JsonNode offer = next(b, "offer");
        assertEquals(alicePeerId, offer.path("from").asString());
        assertEquals("x", offer.path("payload").path("sdp").asString());

        // Leaving notifies the rest of the room.
        send(b, "{\"type\":\"leave\",\"roomId\":\"" + room + "\"}");
        JsonNode left = next(a, "peer-left");
        assertEquals(bobPeerId, left.path("peerId").asString());
    }

    @Test
    void relay_FromSomeoneNotInTheRoom_IsDropped() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        enter(alice, "start", room);
        Client a = connectAs(alice);
        Client outsider = connectAs(newUser());

        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(a, "room-created");

        send(outsider, "{\"type\":\"offer\",\"roomId\":\"" + room + "\",\"payload\":{\"sdp\":\"evil\"}}");

        assertNull(a.messages.poll(1, TimeUnit.SECONDS), "outsider's broadcast must not reach room members");
    }

    @Test
    void chat_FromSomeoneNotInTheRoom_IsDropped() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        enter(alice, "start", room);
        Client a = connectAs(alice);
        Client outsider = connectAs(newUser());

        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(a, "room-created");

        send(outsider, "{\"type\":\"chat\",\"roomId\":\"" + room + "\",\"to\":\"__everyone__\",\"text\":\"spam\"}");

        assertNull(a.messages.poll(1, TimeUnit.SECONDS), "an outsider's chat must not reach room members");
    }

    @Test
    void relayedMessages_CarryTheSendersRealIdentity_NotWhatThePayloadClaims() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        AuthResponse bob = newUser();
        enter(alice, "start", room);
        enter(bob, "join", room);
        Client a = connectAs(alice);
        Client b = connectAs(bob);

        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(a, "room-created");
        send(b, "{\"type\":\"join\",\"roomId\":\"" + room + "\"}");
        String bobPeerId = next(b, "existing-peers").path("selfId").asString();

        // Alice's payload claims to be someone else, by id and by name.
        String impostor = UUID.randomUUID().toString();
        send(a, "{\"type\":\"offer\",\"roomId\":\"" + room + "\",\"to\":\"" + bobPeerId
                + "\",\"payload\":{\"userId\":\"" + impostor + "\",\"name\":\"Mallory\"}}");
        JsonNode offer = next(b, "offer");
        assertEquals(alice.user().id().toString(), offer.path("fromUserId").asString());
        assertEquals(alice.user().displayName(), offer.path("fromName").asString());

        send(a, "{\"type\":\"chat\",\"roomId\":\"" + room + "\",\"to\":\"__everyone__\",\"fromName\":\"Mallory\",\"text\":\"hi\"}");
        assertEquals(alice.user().displayName(), next(b, "chat").path("fromName").asString());
    }

    @Test
    void chat_DirectMessage_OnlyReachesAddressedPeer() throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        AuthResponse bob = newUser();
        AuthResponse carol = newUser();
        enter(alice, "start", room);
        enter(bob, "join", room);
        enter(carol, "join", room);
        Client a = connectAs(alice);
        Client b = connectAs(bob);
        Client c = connectAs(carol);

        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(a, "room-created");
        send(b, "{\"type\":\"join\",\"roomId\":\"" + room + "\"}");
        String bobPeerId = next(b, "existing-peers").path("selfId").asString();
        send(c, "{\"type\":\"join\",\"roomId\":\"" + room + "\"}");
        next(c, "existing-peers");

        send(a, "{\"type\":\"chat\",\"roomId\":\"" + room + "\",\"to\":\"" + bobPeerId + "\",\"text\":\"psst\"}");

        JsonNode dm = next(b, "chat");
        assertEquals("psst", dm.path("text").asString());
        assertEquals("__dm__", dm.path("to").asString());

        String leaked;
        while ((leaked = c.messages.poll(500, TimeUnit.MILLISECONDS)) != null) {
            assertFalse(leaked.contains("psst"), "DM leaked to a third participant: " + leaked);
        }
    }

    // ---- malformed and large messages ---------------------------------------

    /** Alice starts a room and Bob joins it; returns their clients. */
    private Client[] aliceAndBobInRoom(AuthResponse alice, AuthResponse bob, String room) throws Exception {
        enter(alice, "start", room);
        enter(bob, "join", room);
        Client a = connectAs(alice);
        Client b = connectAs(bob);
        send(a, "{\"type\":\"start\",\"roomId\":\"" + room + "\"}");
        next(a, "room-created");
        send(b, "{\"type\":\"join\",\"roomId\":\"" + room + "\"}");
        next(b, "existing-peers");
        return new Client[] {a, b};
    }

    @Test
    void malformedMessages_AreIgnored_SocketStaysUsable_AndTokenIsNeverLogged(CapturedOutput output) throws Exception {
        String room = room();
        AuthResponse alice = newUser();
        Client[] clients = aliceAndBobInRoom(alice, newUser(), room);
        Client a = clients[0];
        Client b = clients[1];

        send(a, "this is not json");
        send(a, "{\"roomId\":\"" + room + "\"}");                                   // no type
        send(a, "{\"type\":\"offer\",\"payload\":{}}");                              // no roomId
        send(a, "{\"type\":\"chat\",\"to\":\"__everyone__\",\"text\":\"x\"}");      // no roomId

        // Still connected and still relaying.
        send(a, "{\"type\":\"chat\",\"roomId\":\"" + room + "\",\"to\":\"__everyone__\",\"text\":\"still here\"}");
        assertEquals("still here", next(b, "chat").path("text").asString());
        assertFalse(a.closed.isDone(), "a malformed message must not close the sender's socket");
        assertFalse(output.getAll().contains(alice.token()), "the token in the auth message must never reach the logs");
    }

    @Test
    void messagesLargerThan8KiB_AreDelivered() throws Exception {
        String room = room();
        Client[] clients = aliceAndBobInRoom(newUser(), newUser(), room);
        String longText = "x".repeat(20_000);

        send(clients[0], "{\"type\":\"chat\",\"roomId\":\"" + room + "\",\"to\":\"__everyone__\",\"text\":\"" + longText + "\"}");

        assertEquals(longText, next(clients[1], "chat").path("text").asString());
        assertFalse(clients[0].closed.isDone(), "a large message must not close the sender's socket");
    }
}

package com.convo.backend;

import com.convo.backend.auth.dto.SignupRequest;
import com.convo.backend.auth.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

// The reason the frontend shows the user travels in the body as "message",
// over a real server so it's exactly what the browser receives.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ErrorMessagesOverHttpTest {

    @LocalServerPort
    private int port;

    @Autowired
    private AuthService authService;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    private record Reply(int status, JsonNode body) {}

    private Reply post(String path, String json, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), mapper.readTree(response.body()));
    }

    private static String uniqueEmail() {
        return "messages-" + UUID.randomUUID() + "@example.com";
    }

    private static String signupJson(String firstName, String email, String password, String confirm) {
        return """
                {"firstName":"%s","lastName":"Tester","email":"%s","password":"%s","confirmPassword":"%s"}
                """.formatted(firstName, email, password, confirm);
    }

    @Test
    void duplicateEmail_SaysSo() throws Exception {
        String email = uniqueEmail();
        authService.signup(new SignupRequest("Ok", "Tester", email, "secret123", "secret123"));

        Reply reply = post("/api/backend/auth/signup", signupJson("Ok", email, "secret123", "secret123"));

        assertEquals(409, reply.status());
        assertEquals("Email already registered", reply.body().path("message").asString());
    }

    @Test
    void wrongPassword_SaysSo() throws Exception {
        String email = uniqueEmail();
        authService.signup(new SignupRequest("Ok", "Tester", email, "secret123", "secret123"));

        Reply reply = post("/api/backend/auth/login", "{\"email\":\"" + email + "\",\"password\":\"wrong-one\"}");

        assertEquals(401, reply.status());
        assertEquals("Invalid email or password", reply.body().path("message").asString());
    }

    @Test
    void invalidField_NamesTheProblem() throws Exception {
        Reply reply = post("/api/backend/auth/signup", signupJson("N".repeat(200), uniqueEmail(), "secret123", "secret123"));

        assertEquals(400, reply.status());
        assertEquals("First name must be at most 70 characters.", reply.body().path("message").asString());
    }

    @Test
    void severalInvalidFields_AreAllReported() throws Exception {
        Reply reply = post("/api/backend/auth/signup", signupJson("", "not-an-email", "secret123", "secret123"));

        assertEquals(400, reply.status());
        assertEquals("Enter a valid email address. First name is required.", reply.body().path("message").asString());
    }

    @Test
    void joiningAnUnknownMeeting_SaysItWasNotFound() throws Exception {
        String token = authService.signup(new SignupRequest("Ok", "Tester", uniqueEmail(), "secret123", "secret123")).token();

        Reply reply = post("/api/backend/meeting-entry", "{\"command\":\"join\",\"roomId\":\"no-such-meeting\"}",
                "Authorization", "Bearer " + token);

        assertEquals(404, reply.status());
        assertEquals("Meeting not found", reply.body().path("message").asString());
    }
}

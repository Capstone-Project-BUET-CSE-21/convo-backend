package com.convo.backend;

import com.convo.backend.auth.dto.SignupRequest;
import com.convo.backend.auth.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

// Real server on a random port, not MockMvc. When a controller rejects a
// request, Tomcat forwards it to /error to render the response, and that
// forward passes through Spring Security again; MockMvc never makes it, so
// only a real server shows whether clients receive the intended status.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ErrorStatusOverHttpTest {

    // Must match app.internal.service-key in src/test/resources/application.properties.
    private static final String SERVICE_KEY = "test-internal-service-key";

    @LocalServerPort
    private int port;

    @Autowired
    private AuthService authService;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String json, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        if (json == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json");
            request.method(method, HttpRequest.BodyPublishers.ofString(json));
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String uniqueEmail() {
        return "http-" + UUID.randomUUID() + "@example.com";
    }

    private static String signupJson(String email, String password, String confirmPassword) {
        return """
                {"firstName":"Http","lastName":"Tester","email":"%s","password":"%s","confirmPassword":"%s"}
                """.formatted(email, password, confirmPassword);
    }

    private String newUserToken() {
        return authService.signup(new SignupRequest("Http", "Tester", uniqueEmail(), "secret123", "secret123")).token();
    }

    @Test
    void signup_DuplicateEmail_Is409() throws Exception {
        String email = uniqueEmail();
        authService.signup(new SignupRequest("Http", "Tester", email, "secret123", "secret123"));

        assertEquals(409, send("POST", "/api/backend/auth/signup", signupJson(email, "secret123", "secret123")).statusCode());
    }

    @Test
    void signup_PasswordsDontMatch_Is400() throws Exception {
        assertEquals(400, send("POST", "/api/backend/auth/signup", signupJson(uniqueEmail(), "secret123", "different1")).statusCode());
    }

    @Test
    void meetingEntry_JoinUnknownMeeting_Is404() throws Exception {
        String body = "{\"command\":\"join\",\"roomId\":\"" + UUID.randomUUID() + "\"}";

        assertEquals(404, send("POST", "/api/backend/meeting-entry", body,
                "Authorization", "Bearer " + newUserToken()).statusCode());
    }

    @Test
    void meetingEntry_StartSomeoneElsesMeeting_Is409_ButTheHostCanRestartIt() throws Exception {
        String hostToken = newUserToken();
        String start = "{\"command\":\"start\",\"roomId\":\"room-" + UUID.randomUUID() + "\"}";
        assertEquals(200, send("POST", "/api/backend/meeting-entry", start, "Authorization", "Bearer " + hostToken).statusCode());

        assertEquals(409, send("POST", "/api/backend/meeting-entry", start,
                "Authorization", "Bearer " + newUserToken()).statusCode());
        assertEquals(200, send("POST", "/api/backend/meeting-entry", start,
                "Authorization", "Bearer " + hostToken).statusCode());
    }

    @Test
    void internalApi_WrongServiceKey_Is403() throws Exception {
        assertEquals(403, send("GET", "/api/backend/internal/meetings/any/participants", null,
                "X-Internal-Service-Key", "wrong-key").statusCode());
    }

    @Test
    void internalApi_UnknownMeeting_Is404() throws Exception {
        assertEquals(404, send("GET", "/api/backend/internal/meetings/" + UUID.randomUUID() + "/participants", null,
                "X-Internal-Service-Key", SERVICE_KEY).statusCode());
    }

    @Test
    void protectedEndpoints_WithoutToken_StayAt401() throws Exception {
        assertEquals(401, send("GET", "/api/backend/auth/me", null).statusCode());
        assertEquals(401, send("POST", "/api/backend/meeting-entry",
                "{\"command\":\"join\",\"roomId\":\"x\"}").statusCode());
    }
}

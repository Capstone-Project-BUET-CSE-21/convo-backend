package com.convo.backend;

import com.convo.backend.auth.dto.SignupRequest;
import com.convo.backend.auth.repository.UserRepository;
import com.convo.backend.auth.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;

// Input that doesn't fit a column, or that BCrypt can't hash, must be refused
// as a client error, never surface as a 500. Real server on a random port so
// the statuses are the ones clients actually receive.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InputLimitsOverHttpTest {

    @LocalServerPort
    private int port;

    @Autowired
    private AuthService authService;

    @MockitoSpyBean
    private UserRepository userRepository;

    private final HttpClient http = HttpClient.newHttpClient();

    private int post(String path, String json, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static String uniqueEmail() {
        return "limits-" + UUID.randomUUID() + "@example.com";
    }

    private static String signupJson(String firstName, String email, String password) {
        return """
                {"firstName":"%s","lastName":"Tester","email":"%s","password":"%s","confirmPassword":"%s"}
                """.formatted(firstName, email, password, password);
    }

    @Test
    void signup_NameTooLongForTheDisplayNameColumn_Is400() throws Exception {
        assertEquals(400, post("/api/backend/auth/signup", signupJson("N".repeat(200), uniqueEmail(), "secret123")));
    }

    @Test
    void signup_PasswordOver72Bytes_Is400() throws Exception {
        // 72 characters, but 144 bytes: BCrypt only takes 72 bytes.
        assertEquals(400, post("/api/backend/auth/signup", signupJson("Ok", uniqueEmail(), "é".repeat(72))));
    }

    @Test
    void login_PasswordOver72Bytes_Is401() throws Exception {
        String email = uniqueEmail();
        authService.signup(new SignupRequest("Ok", "Tester", email, "secret123", "secret123"));

        assertEquals(401, post("/api/backend/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + "é".repeat(72) + "\"}"));
    }

    @Test
    void signup_SameEmailRacingPastTheExistenceCheck_Is409() throws Exception {
        String email = uniqueEmail();
        authService.signup(new SignupRequest("Ok", "Tester", email, "secret123", "secret123"));
        // A concurrent signup checks before the first one commits, so it sees
        // no existing account and reaches the database's unique constraint.
        doReturn(false).when(userRepository).existsByEmailIgnoreCase(anyString());

        assertEquals(409, post("/api/backend/auth/signup", signupJson("Ok", email, "secret123")));
    }

    @Test
    void meetingEntry_RoomIdLongerThan64_Is400() throws Exception {
        String token = authService.signup(new SignupRequest("Ok", "Tester", uniqueEmail(), "secret123", "secret123")).token();

        assertEquals(400, post("/api/backend/meeting-entry",
                "{\"command\":\"start\",\"roomId\":\"" + "x".repeat(100) + "\"}", "Authorization", "Bearer " + token));
    }
}

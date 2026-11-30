package com.convo.backend.config;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

// Errors this service raises on purpose carry a reason written for the person
// using the app ("Email already registered", "Meeting not found"), and the
// validation messages on the request DTOs are written the same way; the
// frontend shows either as {"message": ...}. Spring Boot's default error body
// leaves reasons out, which stays the right default for everything else: an
// unexpected exception's message can describe internals.
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleStatus(ResponseStatusException ex) {
        HttpStatusCode status = ex.getStatusCode();
        String reason = ex.getReason();
        if (reason == null) {
            HttpStatus known = HttpStatus.resolve(status.value());
            reason = known != null ? known.getReasonPhrase() : "Request failed";
        }
        return body(status, reason);
    }

    // Every invalid field, sorted so the message is the same on every request.
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleInvalid(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .collect(Collectors.joining(" "));
        return body(HttpStatus.BAD_REQUEST, message.isEmpty() ? "The request is invalid." : message);
    }

    private static ResponseEntity<Map<String, Object>> body(HttpStatusCode status, String message) {
        return ResponseEntity.status(status).body(Map.of("status", status.value(), "message", message));
    }
}

package com.convo.backend.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// Limits match the users table: "first last" must fit display_name (150) and
// the email fits its column (255; 254 is the longest valid address). The
// password limit is in characters here; AuthService also checks BCrypt's
// 72-byte limit, which accented and non-Latin characters reach sooner. The
// messages are shown to the user as written (see ApiExceptionHandler).
public record SignupRequest(
        @NotBlank(message = "First name is required.")
        @Size(max = 70, message = "First name must be at most 70 characters.")
        String firstName,
        @NotBlank(message = "Last name is required.")
        @Size(max = 70, message = "Last name must be at most 70 characters.")
        String lastName,
        @Email(message = "Enter a valid email address.")
        @NotBlank(message = "Email is required.")
        @Size(max = 254, message = "Email must be at most 254 characters.")
        String email,
        @NotBlank(message = "Password is required.")
        @Size(min = 6, max = 72, message = "Password must be 6 to 72 characters.")
        String password,
        @NotBlank(message = "Please confirm your password.")
        String confirmPassword
) {
}

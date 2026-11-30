package com.convo.backend.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// Limits match the users table: "first last" must fit display_name (150) and
// the email fits its column (255; 254 is the longest valid address). The
// password limit is in characters here; AuthService also checks BCrypt's
// 72-byte limit, which accented and non-Latin characters reach sooner.
public record SignupRequest(
        @NotBlank @Size(max = 70) String firstName,
        @NotBlank @Size(max = 70) String lastName,
        @Email @NotBlank @Size(max = 254) String email,
        @NotBlank @Size(min = 6, max = 72) String password,
        @NotBlank String confirmPassword
) {
}

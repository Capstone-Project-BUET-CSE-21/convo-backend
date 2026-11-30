package com.convo.backend.signalling.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// roomId fits meetings.meeting_code (64). The messages are shown to the user
// as written (see ApiExceptionHandler).
public record MakeMeetingEntryRequest(
        @NotBlank(message = "Meeting command is required.")
        String command,
        @NotBlank(message = "Meeting code is required.")
        @Size(max = 64, message = "Meeting code must be at most 64 characters.")
        String roomId) {
}

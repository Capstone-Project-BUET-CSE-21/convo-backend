package com.convo.backend.signalling.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// roomId fits meetings.meeting_code (64).
public record MakeMeetingEntryRequest(
        @NotBlank String command,
        @NotBlank @Size(max = 64) String roomId) {
}

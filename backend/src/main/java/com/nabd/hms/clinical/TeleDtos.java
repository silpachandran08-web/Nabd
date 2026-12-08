package com.nabd.hms.clinical;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/** CLN-059: request and response shapes of the teleconsult endpoints. */
final class TeleDtos {

    private TeleDtos() {
    }

    @Schema(name = "Cln059Identity")
    record Identity(@NotNull @Pattern(regexp = "known_patient|photo_id|verbal_demographics") String method, @Size(max = 40) String idType) {
    }

    @Schema(name = "Cln059ChecksRequest")
    record ChecksRequest(@NotNull @Valid Identity identityVerified, @NotNull @Pattern(regexp = "implied_patient_initiated|explicit") String consent,
                         boolean recordingConsent, @NotNull @Pattern(regexp = "video|audio|text") String modality) {
    }

    @Schema(name = "Cln059ChecksResponse")
    record ChecksResponse(boolean checksComplete, boolean firstConsult, String consent) {
    }

    @Schema(name = "Cln059RoomResponse")
    record RoomResponse(String roomRef, String doctorJoinUrl, Instant expiresAt) {
    }

    @Schema(name = "Cln059LinkResponse")
    record LinkResponse(String path, Instant expiresAt) {
    }

    /** What the visit record shows once the call is over (or while it runs). */
    @Schema(name = "Cln059SessionView")
    record SessionView(boolean exists, boolean firstConsult, boolean checksComplete, String identityMethod, String idType, String consent,
                       boolean recordingConsent, String modality, Instant startedAt, Instant endedAt, Integer durationSeconds, Instant deviceCheckAt) {
    }

    @Schema(name = "Cln059PublicDoctor")
    record PublicDoctor(String name, String registrationNo) {
    }

    /** state: waiting_for_doctor | too_early | device_check | ready | ended. joinUrl only when ready. */
    @Schema(name = "Cln059PublicSession")
    record PublicSession(PublicDoctor doctor, Instant startsAt, Instant opensAt, String state, String modality, String joinUrl) {
    }
}

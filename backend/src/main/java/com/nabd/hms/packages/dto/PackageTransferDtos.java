package com.nabd.hms.packages.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.UUID;

/** FIN-029: transfer sessions to a family member, and upgrade or downgrade a package. */
public final class PackageTransferDtos {

    private PackageTransferDtos() {
    }

    @Schema(name = "PackageTransferRequest")
    public record TransferRequest(@NotNull UUID recipientPatientId) {
    }

    /** otpSentTo is masked; the code itself is never returned. */
    @Schema(name = "PackageTransferResponse")
    public record TransferResponse(UUID transferId, String otpSentTo) {
    }

    @Schema(name = "PackageTransferConfirmRequest")
    public record ConfirmRequest(@NotNull @Pattern(regexp = "[0-9]{6}") String otp) {
    }

    @Schema(name = "PackageTransferConfirmResponse")
    public record ConfirmResponse(UUID newHolderPatientId) {
    }

    @Schema(name = "PackageChangeRequest")
    public record ChangeRequest(@NotNull UUID targetPackageId,
                                /* how the balance of an upgrade is collected now; left out, it stays due on the new invoice */
                                @Pattern(regexp = "cash|card|upi|other") String paymentMethod) {
    }

    /** All amounts in minor units. payableMinor is what the patient pays on an upgrade, refundMinor what goes back on a downgrade. */
    @Schema(name = "PackageChangeResponse")
    public record ChangeResponse(UUID creditNoteId, UUID newInstanceId, UUID newInvoiceId, long creditMinor,
                                 Long payableMinor, Long refundMinor, UUID refundRequestId) {
    }

    @Schema(name = "PackageChangePreview")
    public record ChangePreview(String targetPackageName, String currency, long creditMinor, long newPriceMinor,
                                long payableMinor, long refundMinor) {
    }
}

package com.nabd.hms.pharmacy.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PHL-033: the light customer list of a standalone pharmacy. */
public final class CustomerDtos {

    private CustomerDtos() {
    }

    /** One past purchase: the bill's date, its total and the item names on it (at most 5 shown). */
    @Schema(name = "PharmacyCustomerPurchase")
    public record Purchase(UUID invoiceId, String invoiceNumber, Instant purchasedAt, BigDecimal total, List<String> items) {
    }

    /** phoneMasked: only the last 4 digits; hasAddress: whether an H1 sale can be recorded without asking. */
    @Schema(name = "PharmacyCustomer")
    public record Customer(UUID patientId, String name, String phoneMasked, boolean hasAddress, List<Purchase> lastPurchases) {
    }

    /** Name and phone are all a new customer needs. consentBasis is what the pharmacist stated after showing the privacy notice. */
    @Schema(name = "PharmacyCustomerCreateRequest")
    public record CreateRequest(@NotBlank @Size(max = 120) String name, @NotBlank @Size(max = 20) String phone, @Size(max = 300) String address,
                                @NotBlank @Pattern(regexp = "consent|contract|legal_obligation") String consentBasis, @NotNull Boolean noticeShown) {
    }

    /** created=false: the same phone and name was already on the list and is returned as is. */
    @Schema(name = "PharmacyCustomerCreated")
    public record Created(Customer customer, boolean created) {
    }

    @Schema(name = "PharmacyCustomerAddressRequest")
    public record AddressRequest(@NotBlank @Size(max = 300) String address) {
    }
}

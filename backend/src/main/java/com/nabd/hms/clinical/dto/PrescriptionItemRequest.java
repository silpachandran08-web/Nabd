package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/** overrides: the doctor's decisions for this line's warnings (may be null/empty). A decision already
 * recorded for the same drug and warning is kept when it is omitted, never silently cleared.
 * DOC-033 structured fields (all optional, older clients omit them): brandName (the safety checks run on drugName
 * AND brandName), sigPattern (e.g. "1-0-1"), route, quantity + quantityUnit (as entered by the doctor; the server
 * never derives or converts them).
 * CLN-021: drugId (optional) is a drug master id; the server stores it with the generic name snapshot and runs the safety
 * checks on its ingredients and classes as well as on the text. A line without it is "uncoded" and checked by text only. */
public record PrescriptionItemRequest(@NotBlank @Size(max = 200) String drugName, String dosage, String frequency, String duration,
                                       String instructions, @Valid List<RxWarningDecision> overrides,
                                       @Size(max = 200) String brandName, @Size(max = 40) String sigPattern,
                                       @Size(max = 40) String route,
                                       @DecimalMin(value = "0", inclusive = false) @Digits(integer = 6, fraction = 2) BigDecimal quantity,
                                       @Size(max = 40) String quantityUnit,
                                       @Size(max = 80) String drugId,
                                       // CLN-024 (optional): days the line stays valid from signing (null = the class default; a
                                       // controlled class ignores it) and refills after the first dispense (null = 0)
                                       @Min(1) @Max(365) Integer validityDays,
                                       @Min(0) @Max(5) Integer refills,
                                       // PHL-016 (optional, null = false): the prescriber forbids the pharmacist substituting this line
                                       Boolean noSubstitution,
                                       // CLN-057: null = allopathic. homeopathic needs remedy; ayurvedic needs herbal; drugName is replaced by the remedy or
                                       // formulation name on save. 422 LINE_KIND_FIELDS when the parts do not fit the kind.
                                       @Pattern(regexp = "allopathic|homeopathic|ayurvedic") @Schema(allowableValues = {"allopathic", "homeopathic", "ayurvedic"}) String lineKind,
                                       @Valid RxRemedyLine remedy, @Valid RxHerbalLine herbal) {

    /** Keeps the pre-CLN-024 shape (no validity or refills: the class default) compiling. */
    public PrescriptionItemRequest(String drugName, String dosage, String frequency, String duration, String instructions,
                                    List<RxWarningDecision> overrides, String brandName, String sigPattern, String route,
                                    BigDecimal quantity, String quantityUnit, String drugId) {
        this(drugName, dosage, frequency, duration, instructions, overrides, brandName, sigPattern, route, quantity, quantityUnit, drugId,
                null, null, null, null, null, null);
    }

    /** Keeps pre-DOC-033 call sites (favourite sets) compiling: no structured fields. */
    public PrescriptionItemRequest(String drugName, String dosage, String frequency, String duration,
                                    String instructions, List<RxWarningDecision> overrides) {
        this(drugName, dosage, frequency, duration, instructions, overrides, null, null, null, null, null, null);
    }

    /** Keeps the pre-CLN-021 shape (no drug master id) compiling. */
    public PrescriptionItemRequest(String drugName, String dosage, String frequency, String duration, String instructions,
                                    List<RxWarningDecision> overrides, String brandName, String sigPattern, String route,
                                    BigDecimal quantity, String quantityUnit) {
        this(drugName, dosage, frequency, duration, instructions, overrides, brandName, sigPattern, route, quantity, quantityUnit, null);
    }
}

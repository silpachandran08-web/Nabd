package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/** CLN-057 (HOM-02): the remedy of a homeopathic line, e.g. Pulsatilla / 200C / globules / "4 pills once weekly x 4". The service
 * checks the required parts (422 LINE_KIND_FIELDS) and the potency notation (30C, 200C, 6X, 1M, LM1, Q). */
@Schema(name = "RxRemedyLine")
public record RxRemedyLine(@Size(max = 120) String name, @Size(max = 20) String potency, @Size(max = 40) String form,
                           @Size(max = 200) String repetition) {
}

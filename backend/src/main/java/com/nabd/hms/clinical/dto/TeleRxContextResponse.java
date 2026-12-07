package com.nabd.hms.clinical.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** CLN-060: the teleconsult context the tele-Rx drug-list rules were (or, on a draft, are being) applied under. modality: video | audio | text
 * (the doctor's declaration; a teleconsult booked as video counts as video). consultType: first | follow_up (derived on the server from this
 * doctor's earlier signed prescriptions for the patient, never sent by the client). Null on an ordinary visit. */
@Schema(name = "Cln060TeleRxContext")
public record TeleRxContextResponse(String modality, String consultType) {
}

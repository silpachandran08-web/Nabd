package com.nabd.hms.shared.phiread;

import com.nabd.hms.messaging.InboxController;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** auto-w3 QA-A IN-13: a thread linked to a family group (patientRef null, familyPatientRefs set) must still be a PHI read of those patients. */
class S3QaAInboxPhiReadTest {

    private static InboxController.ThreadItem thread(UUID patientRef, List<UUID> family) {
        return new InboxController.ThreadItem(UUID.randomUUID(), patientRef, family, "Mother and kids", "preview", 1, 5L,
                new InboxController.Window("open", Instant.now()), "bot", null, false, false, false);
    }

    @Test
    void singlePatientThreadListAndMessagesAreRecorded() {
        UUID p = UUID.randomUUID();
        assertThat(PhiReadCapture.patientIds(new InboxController.ThreadPage(List.of(thread(p, List.of())), null), "patientRef")).containsExactly(p);
        assertThat(PhiReadCapture.patientIds(new InboxController.MessagePage(List.of(), null, p, List.of()), "patientRef")).containsExactly(p);
    }

    @Test
    void familyLinkedThreadListRecordsEveryFamilyMember() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        assertThat(PhiReadCapture.patientIds(new InboxController.ThreadPage(List.of(thread(null, List.of(a, b))), null), "patientRef"))
                .as("the list shows a family thread's name and preview but records no read").containsExactlyInAnyOrder(a, b);
    }

    @Test
    void familyLinkedThreadMessagesRecordAReadOfSomeone() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        // MessagePage carries only patientRef; for a not-yet-picked family thread it is null, so the whole conversation is read with no phi_read_log row
        assertThat(PhiReadCapture.patientIds(new InboxController.MessagePage(List.of(new InboxController.MessageItem(UUID.randomUUID(), "in", "patient", "text", null, null,
                null, Instant.now(), null, "whatsapp", null, null)), null, null, List.of(a, b)), "patientRef")).containsExactlyInAnyOrder(a, b);
    }
}

# Wave 9 QA-A cases (written before execution). Classes: W9QaA*ApiTest. Role: owner/pharmacist/receptionist token, or Edge service token.
## IDC-010 add family member (W9QaAMemberApiTest)
- M1 adult with phone, no approved proxy_invite template -> 422 invite-not-sent, no patient/proxy/notification stored.
- M2 adult with phone, replay of the same POST -> no 2nd proxy / notification / member.added event.
- M3 boundary: dob exactly 18y ago = adult (no guardian consent needed); 18y minus 1 day = minor (422 guardian-required).
- M4 unknown tenant id path / other tenant's token -> 403; unknown caregiverRef -> 404; staff JWT -> 401.
- M5 adult phone equal to the caregiver's own phone -> must not invite self / must not 500.
## IDC-011 acted-by (W9QaACheckInActedByApiTest)
- C1 Edge check-in with actedByRef of a live proxy -> 201, queue_entries acted_by stamped, proxy.acted audit(check_in).
- C2 stranger / revoked / unknown actedByRef -> 403 not-a-proxy, no queue entry, appointment stays scheduled.
- C3 own check-in leaves acted_by null; unknown patientRef -> 4xx not 500; other tenant id -> 403.
- C4 replay with same Idempotency-Key -> same response, one queue entry, one audit row.
## IDC-005 consent hook (W9QaAConsentApiTest)
- K1 same wamid replayed for a different phone hash -> must not store/leak; no 500.
- K2 granted consent then granted=false for data_processing -> revoked, not silently kept.
- K3 other tenant path 403; unknown language/notice 404/409; no PHI (phone) in event payload.
## PHL-016 substitution (W9QaAPhl016ApiTest; clinical-safety review in report)
- P1 happy: short brand, stocked equivalent, consent+reason -> 201, line + invoice name + audit pharmacy.dispensed has substitutions.
- P2 no_substitution line: GET equivalents-in-proposal empty; POST with substitution -> 409; POST WITHOUT substitution block with another item -> must also 409 (bypass probe).
- P3 free-text Rx line (no drugId) flagged no_substitution, pharmacist fills another item -> must not be allowed (bypass probe).
- P4 controlled brand or controlled candidate -> never offered or accepted (direct POST with consent).
- P5 consent=false / reason blank / reason > 200 -> 400; substitution block on a non-substituted line -> 400; nothing stored.
- P6 flag cannot be changed after sign (PATCH signed Rx noSubstitution=false) -> 4xx.
- P7 permission: user without pharmacy:dispense -> 403 on equivalents + dispense; hybrid tenant -> 409.
- P8 cross-tenant: other tenant's item id as equivalents path -> 404; other tenant's item id in dispense line -> 4xx; unknown item id -> 404.
- P9 replay of dispense with same Idempotency-Key -> one dispense, one stock deduction.
## FIN-026 instalments (W9QaAFin026ApiTest)
- F1 remainder on first: 100.01 on 3 -> 33.35/33.33/33.33, sum exact; 15000 on 4 -> 3750 x4; due dates day 0/30/60/90.
- F2 schedule visible (GET instance) before agree; pay before agree 409.
- F3 sessions blocked until agreed + first paid on ALL paths: desk /book, /redeem, WhatsApp booking-request with packageInstanceId.
- F4 validation: instalments 1/5, intervalDays 0/91, plan without count -> 400; pay seq 0/9 -> 404; bad method -> 400; no 500.
- F5 permission: user without packages:create -> 403 on sell-plan, agree, pay.
- F6 cross-tenant agree/pay -> 404; unknown instance id -> 404; second agree 409.
- F7 idempotency: pay seq1 replay with same key -> one payment; agree replay same key -> same 200.
- F8 refunded/cancelled instance cannot take instalment payments; liability paid/unpaid sums.

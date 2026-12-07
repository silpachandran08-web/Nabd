# Game day: breach drill in drill mode

Story PLT-051. A drill opens a case with `drill: true`: the whole flow runs (paging, clocks, notification log, close) but no email goes to a clinic owner and no regulator or patient
message is sent; log entries show mode *simulated*. Closing a drill case records the drill date per affected clinic (`GET /v1/platform/incidents/drill-status`), which the clinic health card (PLT-050) reads.

## Script (about 45 minutes, DPO leads, SRE and one engineer join)
1. Open a drill case: severity high, category `drill_data_exposure`, two test clinics in IN, detected = now.
2. Check the DPO page email arrived marked DRILL within 5 minutes.
3. Watch the CERT-In chip; log "CERT-In report filed" at a realistic time; check the clock turns *Filed in time*.
4. Log the clinic owner notice, the Board notice and a patient notice; each must show template version and mode *simulated*.
5. Contain, add notes, close with a root cause. Check the drill date shows for both clinics.

## Findings
Record each finding below with owner and due date. **No human game day has been run yet**: the automated drill-mode test (`Plt051IncidentApiTest.drillRunsTheWholeFlowWithoutSendingAndRecordsTheDrillDatePerClinic`) proves the mechanics only. The story's "tested in a game day before GA" criterion stays open until this table has a dated run.

| Date | Participants | Finding | Owner | Due | Status |
|---|---|---|---|---|---|
| | | | | | |

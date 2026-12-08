# Runbook: CERT-In incident report (6 hours)

Story PLT-051 (T-240). Owner: Nabd Compliance Ops (the DPO). India only. The CERT-In directions of 28 April 2022 require a reportable cyber security incident
to be reported within 6 hours of noticing it; confirm the current reporting address, form and incident categories on cert-in.org.in before the first real use
(counsel / security owner to verify; the console does not hold them). The case clock is `detected + 6 h` and turns red at 4 h 30 min.

## Steps
1. Open the case the moment an incident is suspected (`breach-dpdp.md`, step 1). The clock starts at detection.
2. Fill the template below from facts only. Unknown items are written "unknown at <time>"; a first report with gaps on time beats a complete one late.
3. File it with CERT-In by the channel CERT-In currently publishes. Keep the acknowledgement.
4. In the case: log "CERT-In report filed" (template `cert_in_report`, channel `regulator_form` or `email`). The clock shows *Filed in time* or *Filed late*.
5. Send updates to CERT-In as facts firm up; log each in the case as a note.

## Report template (no patient data in any field)
```
Reported by: Nabd Compliance Ops (name, role, contact)           Case reference: <case id>
Entity: Nabd HMS (SaaS operator), affected clinic(s): <count and region, names only if requested by CERT-In>
Incident type / category: <as per CERT-In's category list>        Severity: <low|medium|high|critical>
Detected at (IST): <detected_at>      First reported to CERT-In at (IST): <time>
What happened (facts only): <one paragraph>
Systems affected: <services, data stores, regions>    Records affected (estimate): <number or "unknown">
Data categories involved (not the data): <e.g. contact details, clinical notes>
Containment so far: <actions with times>
Indicators of compromise available: <IPs, hashes, accounts, or "none yet">
Next update due at: <time>
```

## After filing
Retain logs for the CERT-In period (180 days in India, ADR-0016) and attach the log extract reference to the case notes (the reference only, not the log).

// PHL-049: the public lab report verify page (the QR on a report PDF opens <patient-web>/lab/verify/<code>). The code is 32 hex
// characters; anything else reads like an unknown report, without a call.
export type LabVerification = { clinicName: string; version: number; superseded: boolean; latestVersion: number; issuedAt: string; pdfSha256: string };
export const LAB_CODE = /^[0-9a-f]{32}$/;
export const isLabCode = (c: string | null | undefined): c is string => typeof c === "string" && LAB_CODE.test(c);

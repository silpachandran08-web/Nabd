# Nabd HMS code map

Read this first, then only the files your story touches. Facts read from the repo; refresh after a big refactor.
Sprint rules: `CLAUDE.md` (section "Sprint workflow"), engineering rules: `.claude/skills/nabd-dev/SKILL.md`.

## 1. Backend (`backend/`, Spring Boot, Java 21 in CI, Maven)
Root package `com.nabd.hms` in `backend/src/main/java/com/nabd/hms/`; entry `NabdHmsApplication.java`.
Config in `backend/src/main/resources/` (`application.yml`, `application-worker.yml`, `rls-exemptions.txt`).
Flyway is disabled in the API; migrations live in `db/migrations` (see section 4).

Modules (one directory each):
- `auth`: login, MFA, branches, break-glass (`AuthController`, `AuthService`, `BreakGlassService`).
- `billing`: checkout, pricing, credit notes, day close (`CheckoutController`, `CheckoutService`, `DayCloseController`).
- `clinical`: encounters, allergies, prescriptions, attachments, active medicines (`AllergyService`, `ActiveMedicinesService`).
- `common`: shared infra: `ApiException`, `GlobalExceptionHandler`, `AuditService`, outbox (`OutboxDispatcher`, `OutboxEventHandler`), clock.
- `config`: Spring config: `SecurityConfig`, `JwtConfig`, `OpenApiConfig`, `InternalCallerFilter`, outbox/auth properties.
- `engagement`: recalls (`RecallController`, `RecallService`; has `api/` and `dto/`).
- `exchange`: FHIR bundles for consults (`ConsultFhirService`; `api/`, `internal/bundle`).
- `iam`: actor directory and practitioner records ports (`ActorDirectory`, `internal/Jdbc*`).
- `identity`: ABDM / health IDs (`abdm/`, `AbdmGateway`, `HealthIds`).
- `insurance`: claims and coverage (`ClaimsGateway`, `InsuranceService`, `InsuranceController`).
- `lab`: lab catalogue, orders, collection (`LabOrderController`, `LabCollectionService`).
- `messaging`: WhatsApp/comms sender client, usage alerts, consent export (`CommsSenderClient`, `MessageUsageService`).
- `nursing`: nursing activity, administration, consents, vaccines (`NursingController`, `ConsentService`).
- `organization`: tenant/clinic setup by sub-package: `branch`, `department`, `region`, `series`, `setup`, `bookingpolicy`, `dpa`, `golive`, `licence`, `offboarding`, `dataimport`, `export`, `trial`; `api/` holds published ports.
- `owner`: owner console (`OwnerController`, `OwnerService`, `dto/`).
- `packages`: treatment packages and cards (`PackageController`, `PackageInstanceService`).
- `patient`: patients, households, duplicates, brand directory, chat registration (`HouseholdService`, `BrandDirectoryService`).
- `pharmacy`: batches, FEFO picking, goods receipt, paper Rx, dispensing (`PharmacyController`, `BatchService`).
- `platform`: operator (SaaS) plane by sub-package: `access`, `activation`, `audit`, `billing`, `compliance`, `entitlements`, `fleet`, `plans`, `provisioning`, `subscriptions`, `tenant`, `territory`, `ticket`, `trial`, `dto`.
- `queue`: appointments, booking requests, walk-in queue (`AppointmentService`, `BookingRequestService`).
- `realtime`: SSE hub, web push (`RealtimeHub`, `EventsController`, `PushSubscriptionService`).
- `reports`: daily summary, flow overview, live ops, ops alerts (`DailySummaryService`, `LiveOpsService`).
- `shared`: cross-module utilities and ports: `cache/`, `events/consumer`, `files/`, `booking/`, `Idempotent`, `UuidV7`, `PatientDataExporter`.
- `specialty`: specialty catalogue (`SpecialtyController`, `SpecialtyService`).
- `staff`: staff, roles, delegation, access grants (`StaffController`, `RoleService`, `StaffAccessService`).

Layering convention (mixed, check the module before adding a file):
- Older modules are FLAT: `*Controller`, `*Service`, `*Repository` (JDBC), `*Models`/`*Dtos` side by side in one package (for example `billing`, `lab`, `queue`, `staff`).
- Some use a `dto/` sub-package (`engagement`, `owner`, `platform/dto`, `organization/region/dto`).
- Newer modules follow Spring Modulith: `api/` = published interface (`package-info.java` with `@NamedInterface("api")`), `internal/` = implementation, `web/` = controllers. Other modules may only use another module's `api/`.
- Cross-module calls go through the other module's published port/service or an outbox event, never SQL joins.
- Errors: throw `ApiException`; `GlobalExceptionHandler` maps it. Audit through `AuditService`.

Backend tests: `backend/src/test/java/com/nabd/hms/<module>/` mirrors main packages.
- `*ApiTest` and `*IT` = integration (Testcontainers Postgres, base class `support/ApiTestBase.java`); all other `*Test` = unit, no Docker.
- `architecture/` (ArchUnit and Modulith rules: `ArchitectureRulesTest`, `Plt036SingleWriterArchTest`, `TenancyRulesTest`).
- `config/OpenApiSpecApiTest.java` (writes the generated spec), `config/ApiContractGateTest.java` (spec vs controllers).
- `support/` fixtures and stubs; test resources in `backend/src/test/resources/` (golden files, RBAC matrix, safety dictionary).

## 2. Maven services (`services/`, each has its own `pom.xml` and `Dockerfile`, Spring Boot)
- `services/comms-gateway`: outbound/inbound messaging (WhatsApp, SMS), templates, quality, usage; subpackages `send`, `provider`, `inbox`, `consumer`, `gate`, `sender`, `sms`, `store`, `usage`, `schedule`; own DB migrations in `src/main/resources/db/migration`; extra CI checks in `services/comms-gateway/ci`.
- `services/control-plane`: tenant directory and feed, master copy job (`TenantDirectory`, `TenantFeed`, `MasterCopyJob`); own migrations in `src/main/resources/db/migration`; `classification.yaml` holds data classification.
- `services/patient-access-edge`: patient-facing conversational bot (booking, check-in, consent, add-member flows; `ConversationEngine`, `CoreClient`, `CommsClient`); resources in `src/main/resources/bot` and `db`.
- Build: `mvn -B -f services/<name>/pom.xml verify` (CI: `.github/workflows/<name>.yml`); the first two also `docker build -t <name>:ci services/<name>`.

## 3. Frontend (`frontend/`, pnpm + Turborepo, Next.js, Node 22)
Config: `frontend/package.json`, `frontend/pnpm-workspace.yaml`, `frontend/turbo.json`, `frontend/eslint.config.mjs` (module boundaries rules).
Next.js here has breaking changes: read `frontend/apps/staff-web/AGENTS.md` before writing frontend code.
Apps (`frontend/apps/`):
- `staff-web`: staff/owner/platform console. Routes under `app/` with route groups `(auth)`, `(clinic)`, `(owner)`, `(platform)`; clinic pages in `app/(clinic)/<area>/` (patients, billing, lab, pharmacy, nursing, my-day, inbox ...); reusable screen components in `app/components/<area>/`; helpers in `app/lib/` (session and permissions); shell in `app/shell/`; i18n in `i18n/`; check scripts in `scripts/`.
- `patient-web`: patient-facing pages (`app/l`, `app/rx`, `app/profile-claim`, `app/proxy-invite`, `app/export-download`); components in `app/components`, helpers in `app/lib`.
Packages (`frontend/packages/`):
- `api-client`: generated types/Zod/MSW and Permission union in `src/generated` (from `api/openapi/core.yaml`), queries, SSE, mocks.
- `domain`: pure domain logic (vitest).
- `i18n`: message catalogues, glossary.
- `tokens`: design tokens (`--nb-*`), built by `build.mjs`.
- `ui`: shared UI components (`src`).
Tests: `frontend/apps/staff-web/tests/unit` (node:test `*.test.mjs`), `frontend/apps/staff-web/tests/e2e` (Playwright, `visual/` for screenshots), `frontend/apps/patient-web/tests/unit`, `frontend/packages/*/test`.
Permission rule: restricted UI elements are absent, not disabled; `check:permissions` enforces it.

## 4. Migrations (`db/`)
- `db/migrations/V<n>__snake_case_name.sql`, plain integer versions (not zero padded, not dense, many gaps).
- Numbers are reserved centrally in `db/migrations/VERSIONS` (lines `V<n> <story-id>`; header comments say reserve first, in its own PR). CI `ci/migration-lint/lint.py` fails a new file whose number is not reserved (MIG-006) or not greater than the highest on the base branch (MIG-005).
- Next number: highest `V` number in `db/migrations/VERSIONS` (check with `grep '^V' db/migrations/VERSIONS | sed 's/^V//' | sort -n | tail -1`, as of writing 3790) and the highest file in `db/migrations`; take the next higher, add the line to `VERSIONS`.
- Never edit an applied migration. Tenant tables need RLS enabled and forced; exceptions are listed in `backend/src/main/resources/rls-exemptions.txt`.
- `db/deferred` holds parked migrations (not applied); `db/classification.yaml` is the data classification checked by `scripts/ci/classification_check.py`.
- Satellite services keep their own migrations (section 2). Role/bootstrap SQL: `infra/db`.

## 5. API contract (`api/`)
- `api/openapi.yaml`: hand-maintained OpenAPI document (validated in CI stage 1 with openapi_spec_validator).
- `api/openapi/core.yaml`: Core API spec GENERATED from controllers (do not edit by hand; regenerate by running `OpenApiSpecApiTest` with `-Dopenapi.write=true`). Gated by `ApiContractGateTest` (undocumented/phantom operations, `x-required-permission` equals `@PreAuthorize`), `python3 scripts/api/generate_client.py --check` (frontend generated client), and oasdiff breaking-change check (`scripts/ci/api_contract.py`).
- `api/README.md`: conventions (URI versioning `/v1`, RFC 7807 errors, cursor pagination, idempotency key, camelCase).
- `api/events`: one JSON Schema per domain event (`<domain>.<name>.v1.schema.json`) plus `cloudevent.schema.json` envelope. Checked by `python3 scripts/ci/events.py check` (catalogue, PHI denylist, envelope under 2 KB); producer tests emit samples to backend/target/event-samples (generated) which CI validates.

## 6. infra, ci, workflows
- `infra/`: `backup`, `dr`, `db` (role bootstrap SQL), `pgbouncer`, `observability` (alert rules, dashboards, SLO), `preview` (per-PR preview), `prod-in` and `staging-in` (deploy manifests and checks), `residency` (in-country egress sinks), `security` (edge/TLS checks), `terraform`, `ci` (`check-image.sh`, `check-prod-config.py`).
- `ci/`: gate configs and baselines: `quality-gates.json` (coverage gates), `architecture-gate.json` and `architecture-baseline.json`, `dast-gate.json`, `dependency-check-suppressions.xml`, `migration-lint/` (lint.py, migrate-check.sh and tests).
- `scripts/ci/`: the Python gate scripts the workflows call (`arch.py`, `events.py`, `quality.py`, `baseline.py`, `api_contract.py` ...) with `test_*.py` next to them; `scripts/api/generate_client.py`.
- `policies/`: Cedar policies and schema, validated by `policies/validate.sh`.
- `.github/workflows/ci.yml` stages (required on main): `stage1-static` (gitleaks, baseline, Semgrep, frontend typecheck/lint/permissions, OpenAPI valid, event schemas and other gate scripts), `stage2-unit` (frontend unit tests, backend unit tests, architecture gate), `stage3-integration` (Testcontainers + JaCoCo, event/cache sample checks, coverage gates), `stage5-api-contract`, `stage6-build-and-scan` (jar, image, Trivy, OWASP Dependency-Check, pnpm audit, SBOM), `stage7-preview-e2e` (only when `vars.PREVIEW_ENABLED`). Also `cedar-validate` (non-required).
- Service and gate workflows: `comms-gateway.yml`, `control-plane.yml`, `patient-access-edge.yml` (service build/verify, PHI log scan); `migrations.yml` (migration lint, classification, empty-DB migrate); `infra.yml` (terraform checks); `observability.yml`; `prod-config.yml`; `residency.yml`; `security-headers.yml`; `perf-budget.yml`; `frontend-supply-chain.yml`; `phase0-gate.yml`; `clinical-safety-check.yml`, `clin-safety-label.yml`; `log-phi-scan.yml`; `e2e-smoke.yml`, `visual-regression.yml`, `preview.yml`; `release.yml`, `release-checklist.yml`; `dast.yml`; nightlies (`pit-nightly`, `nightly-load`, `journeys-nightly`, `log-phi-nightly`, `residency-nightly`, `comms-sandbox-nightly`) and others (`backup`, `dr-rehearsal`, `prod-in`, `staging-in`).

## 7. Build and test commands (from `.github/workflows/ci.yml` unless noted)
Backend (run in `backend/`):
- Unit (no Docker): `mvn -B -q test -Dtest='!*ApiTest,!*IT' -Dsurefire.failIfNoSpecifiedTests=false`
- Integration (needs Docker): `mvn -B org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent verify org.jacoco:jacoco-maven-plugin:0.8.12:report -Dtest='*ApiTest,*IT' -Dsurefire.failIfNoSpecifiedTests=false -DforkCount=2 -DreuseForks=true`
- Narrow run: `mvn -B -q test -Dtest=<ClassName> -Dsurefire.failIfNoSpecifiedTests=false` (as `ApiContractGateTest` in stage5).
- Package jar: `mvn -B -q -f backend/pom.xml package -Dmaven.test.skip=true`
- Architecture gate (after unit tests): `python3 scripts/ci/arch.py gate backend/target/architecture-violations.json`
Services: `mvn -B -f services/<comms-gateway|control-plane|patient-access-edge>/pom.xml verify`
Frontend (run in `frontend/`): `pnpm install --frozen-lockfile`, then `pnpm turbo run typecheck lint check:permissions check:raw-api` (static) and `pnpm turbo run test` (unit; CI first exports `NABD_REPO_INPUTS` from git hashes of api, .github, perf, renovate.json).
API and events: `python3 -m openapi_spec_validator api/openapi.yaml`; `python3 scripts/ci/events.py check && python3 scripts/ci/test_events.py`; `python3 scripts/api/generate_client.py --check`.
Migrations (`.github/workflows/migrations.yml`): `python3 ci/migration-lint/test_lint.py`; `python3 ci/migration-lint/lint.py --base origin/main`; `python3 scripts/ci/classification_check.py --base origin/main`; `ci/migration-lint/migrate-check.sh` (needs Postgres).
Policies: `policies/validate.sh` (needs the cedar CLI).
Other static gates in stage 1: `python3 scripts/ci/golden_pack.py check`, `brand_visibility_gate.py`, `cache_values.py check`, `uat_pack.py check`, `baseline.py validate`.

## 8. Pitfalls (verified)
- Layout is not uniform (flat vs api/internal/web); copy the neighbouring files in the module you edit, and keep new Modulith modules' `api/` the only cross-module surface.
- `SKILL.md` still says migrations are "V1-V48, next V49" and "Maven+Temurin 17"; that is stale. Use `db/migrations/VERSIONS` and Java 21 (`ci.yml`).
- `api/openapi/core.yaml` is generated; hand edits fail `ApiContractGateTest` and the client `--check`. A new endpoint needs `x-required-permission` matching its `@PreAuthorize`.
- After changing the spec, regenerate the frontend client (`python3 scripts/api/generate_client.py`) or stage5 fails.
- A new migration needs a reserved `VERSIONS` line (in its own PR per the header) and a number above the highest on the base branch.
- `*ApiTest`/`*IT` need Docker (Testcontainers Postgres); name a test `*Test` only if it needs no Docker, or stage2 will run it without containers.
- Never log PHI (`scripts/log-phi-scan.py` runs on services); events must not carry PHI (events.py denylist).
- PATCH is partial: never overwrite columns the request did not send; map constraint violations to 404/400/409, not 500.
- Frontend: hidden, not disabled, for forbidden actions; no raw IDs in forms; `check:raw-api` forbids direct API calls outside the api-client.

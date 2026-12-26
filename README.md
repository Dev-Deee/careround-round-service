# careround-round-service

Ward rounds, patient reviews, clinical notes and emergency episodes. HTTP 8085, gRPC 9096, DB `careround_round_db`.

- **REST:** `/api/v1/rounds`, `/api/v1/reviews`, `/api/v1/notes`, `/api/v1/emergencies`.
- **Events (transactional outbox → Kafka, record key = outbox idempotency key):** `PATIENT_EMERGENCY_DECLARED`,
  `PATIENT_EMERGENCY_RESOLVED`, `PATIENT_REVIEW_COMPLETED`, each with `patientId`, `wardId`, `occurredAt`.
- **Declared emergencies** (`PATIENT_EMERGENCY_DECLARED`) have their own sender thread: tried every second, never behind other
  events, and never dead-lettered. If Kafka refuses one, that is logged as an error and tried again every minute.
- **gRPC clients:** patient-service (`PatientExists`, gives the ward for emergency events), ward-service (`WardExists`
  on round creation, charge-nurse checks), care-task-service (pending task ids before a review resolves).
- Round creation verifies the ward (404 unknown, 503 unreachable). Declaring an emergency never blocks on a lookup:
  if patient-service is down the episode is still created and the event carries `wardId: null`.
- **gRPC server (9096, Phase 10c):** `DischargeNoteService.HasCommittedDischargeNote(patient_id, since)` for
  patient-service's discharge gate (FR-4.1). Answers the newest COMMITTED note with context DISCHARGE for that patient
  committed at or after `since` (note id and commit time), and whether an emergency episode is active. Notes are
  created and committed only by DOCTORs, so the author is always a doctor. Plaintext and unauthenticated like the
  other services' gRPC servers, but bound to `127.0.0.1` by default (`ROUND_GRPC_BIND_ADDRESS`).
- **Notes** now record `committedAt` on commit (additive in `NoteResponse`). Notes committed before Phase 10c have
  none; their `createdAt` stands in.
- **Discharged patients (Phase 10d):** patient-service is asked first. New rounds leave them out (`excludedPatientIds` in
  the response; 409 if nobody is left). New notes → 409, except EMERGENCY notes while an emergency is active. New
  emergencies → 409 with `code: PATIENT_DISCHARGED` (a repeated one: `EMERGENCY_ALREADY_PROCESSED` or `EMERGENCY_ALREADY_ACTIVE`). Resolving a review → 409, also in the seconds before the discharge event has closed it
  (503 if patient-service does not answer). If patient-service does not answer, notes and emergencies are accepted and a WARN line says the check
  was skipped. Always allowed: addenda, committing a draft begun before the discharge, stabilizing an emergency.
- **Reviews and locks:** every write locks its reviews first (id order), then the round, and reads them only then, never
  holding a lock during a gRPC call. A finished review cannot be acknowledged or resolved (409); a draft committed against
  a review that a discharge closed is saved and the review is left alone.
- **Consumes `PATIENT_DISCHARGED`** (patient-service): every PENDING or SUSPENDED review of the patient, also
  in a round already ended (Phase 10d), becomes DISCHARGED, and each round still open re-derives COMPLETED (resolved, carried-forward and
  discharged reviews all count as done). Publishes nothing: no `PATIENT_REVIEW_COMPLETED`, so family is not notified.
  A redelivery finds nothing open. Failures are retried 1/2/4/8 s, then go to `PATIENT_DISCHARGED-dlt`; an event
  without a valid `patientPublicId` goes there at once.
- **Postman:** `postman/` (Emergency flow). The discharge flow is in the gateway's `CareRound-Discharge` collection.

- **Emergencies and rounds (FR-3.2):** a patient whose emergency is active joins a new round `SUSPENDED`, also when their review
  is carried forward; stabilizing opens it. Declaring, stabilizing and creating a round take one Postgres lock per patient,
  before any review or round is locked. Lock order: patient, reviews by id, round.

## Scheduled rounds and task acknowledgement (11c)

- `POST /api/v1/rounds` takes an optional `scheduledFor` (in the future, at most a year ahead): the round is `SCHEDULED` and starts only with
  `POST /api/v1/rounds/{publicId}/start` (doctor, or the ward's active charge nurse; repeatable; `COMPLETED` → 409).
  Nothing starts by itself at the planned time.
- Before the start its reviews cannot be acknowledged, given a note or resolved (409). A patient discharged meanwhile is
  closed as in any round (the start also asks patient-service, for a few seconds at most, and goes ahead with a WARN line for those without an answer; with nobody left the answer is a `COMPLETED` round); one with an active emergency is `SUSPENDED` at the start. `/end` cancels a round never started.
- Doctors only (PRD FR-1.3): `POST /api/v1/reviews/{id}/acknowledge-tasks` `{"taskIds": [...]}`, or for one task
  `POST /api/v1/rounds/{publicId}/patients/{patientId}/tasks/{taskId}/acknowledge`. Every task is named; the server never
  expands "all" (missing, empty or misspelled list → 400). A task that is not pending for this patient → 409. Each
  acknowledgement keeps who and when (`acknowledgements`); repeating one changes nothing.
- Resolving checks the patient's pending tasks at that moment: each must be acknowledged. With none pending, no
  acknowledgement is needed.
- Lock order with a start: patient, reviews by id, round, emergency episode.

## Audit log and access outside the ward (11b)

- **Another ward needs a reason.** Opening or changing a patient whose ward is not the caller's takes the header
  `X-Access-Reason` (5 to 500 characters). Without it: 403 with `"code": "REASON_REQUIRED"`, and nothing is read or changed; ask for
  a reason and repeat the request. With it the access is immediate and flagged for admins. Do not put clinical details in it.
  Admins have no ward, so they always need one. `app.break-glass.require-reason=false` only stops asking; flagging stays.
- A discharged patient is judged by the ward they left. If the ward cannot be found out, the access goes on and is flagged as
  "ward unknown".
- **Never needed** for declaring, stabilizing or looking up an active emergency, nor for an EMERGENCY note while the emergency lasts (recorded with
  the reason `ACTIVE_EMERGENCY`). Those are flagged all the same.
- Everything goes by the patient's own ward, also on a round that takes in patients of several wards: opening its patients, starting or ending it
  needs a reason as soon as the round or one of its patients is of another ward.
- **Acknowledging a task** of another ward needs a reason like any change.
- **Creating a round**, scheduled or not: a doctor, or the active charge nurse of that ward (403 otherwise; ward-service down → 503).
- **A doctor's round list** also has the SCHEDULED rounds of their own ward, whoever made them; `doctorId` = themselves leaves those out.
- **Every change** leaves an entry in `audit_log_entries`, in the same transaction: no entry, no change, **except in an emergency and for work of the system itself** (next points). Reads inside the own ward
  leave one entry per person, ward and kind of data every 15 minutes; every read outside it leaves its own.
- **Emergencies win over the audit log.** Declaring, stabilizing and looking up an emergency, and EMERGENCY notes while it is active, go ahead
  even if the entry cannot be written or the log does not answer. After it was silent once, everything else is refused at once (one
  request every 5 s tries again), so that nobody holds the locks and connections an emergency needs. The missed entry is kept in `audit_missed_entries`, logged at ERROR
  (`AUDIT a change that must not wait went ahead WITHOUT its entry`) and listed for admins at `GET /api/v1/rounds/audit/missed`. Every 30 s the service tries to
  add it to the chain, marked `late` with `occurredAt` = when it really happened. If it cannot be kept either, that ERROR line is the only record.
  Until it is added, nothing protects it from being changed in the database. Acknowledging an emergency's alert is done in
  notification-service, which keeps no audit chain, so the audit log cannot stop it.
- **Work of the system** goes ahead in the same way: closing the reviews of a discharged patient, and completing a round because of that. Its missed entries are kept and added late too.
- Entries are chained by SHA-256 and numbered without gaps. The chain is checked every night (`app.audit.verify-cron`); its newest entry goes to
  the Kafka topic `audit.checkpoints` (kept for ever) every 5 minutes. A break is logged at ERROR with `AUDIT the chain is broken`.
- Admins: `GET /api/v1/rounds/audit?flagged=true&patientId&actorId&from&to&page&size` and `GET /api/v1/rounds/audit/verify` (`missedWaiting` = entries still to be added).
- Entries hold ids only: no names, note text, phone numbers or codes.
- The database user the service uses should only be able to add rows to that table: `infra/up.sh` in the gateway repository creates it (`careround_round_app`, see
  `infra/full/audit-user.sql`). Its tables then belong to the owner, who runs the migrations (`DB_MIGRATION_USERNAME`).

## Read side (rounds)

| Endpoint | Who | Notes |
|---|---|---|
| `GET /api/v1/rounds?wardId&doctorId&status&from&to&page&size` | ADMIN any; DOCTOR own, and in their ward those SCHEDULED or running without a doctor; NURSE = ward's active charge nurse | `doctorId` matches the round's `conductedBy`. Another doctor's `doctorId` → 403. A nurse must give `wardId` (400) and be its active charge nurse (403; ward-service down → 503). `from`/`to` on `createdAt`, `from < to`. Sort `createdAt` desc (older rounds without it last), page/size 20, max 100, `{items, page, size, total}`. |
| `GET /api/v1/rounds/latest-conditions?wardId=&patientIds=` (repeat `patientIds`, at most 50) | DOCTOR, NURSE, ADMIN (another ward: `X-Access-Reason`) | `[{patientId, statusSummary, reviewedAt, doctorId}]`: the last finished review of each patient named, if it was made on this ward. Never reviewed: left out. |
| `GET /api/v1/rounds/{publicId}/patients` | any authenticated | The round's reviews, one per patient (same items as `GET /api/v1/reviews?roundPublicId=`). |

**Round fields added:** `createdBy`, `conductedBy`, `createdAt`, `startedAt`, `endedAt`, `reviewCounts`
`{pending, suspended, resolved}` (carried-forward / discharged reviews are not counted). `conductedBy` is
the doctor who started the round, whoever planned it. Before the start, and when a charge nurse starts it, it is the doctor who planned
it. While it is null, every doctor of the ward sees the running round, and the first to work on a review of it (acknowledge, commit a note
for it, resolve) takes it; a carried-forward
round keeps the original round's doctor. `startedAt` = creation, or the start of a scheduled round. `endedAt` is set when the round becomes `COMPLETED` (ended, or every review terminal).

**Ids.** Reviews add `roundPublicId`; `PATIENT_REVIEW_COMPLETED` adds `roundPublicId`. **Deprecated (kept):**
review `roundId` and the event's `roundId` (round internal id) → use `roundPublicId`. A note's `roundId` is the
round's **publicId**; create rejects an unknown one with 404.

**PRD path → built path.**

| PRD | Built |
|---|---|
| `GET /doctors/{id}/rounds` | `GET /api/v1/rounds?doctorId=` |
| `GET /rounds/{id}/patients` | `GET /api/v1/rounds/{publicId}/patients` |
| — (ward round history) | `GET /api/v1/rounds?wardId=` |

**Older rows** have null `created_by`, `conducted_by`, `created_at`, `started_at`, `ended_at`; they still list
(sorted last) but do not match `doctorId` or `from`/`to`. One-off backfill (not run):

```sql
-- careround_round_db: best-effort conductedBy from the resolving doctor of each round's reviews
UPDATE rounds r SET conducted_by = x.doc FROM (
  SELECT round_id, MIN(resolved_by_doctor_id::text)::uuid AS doc FROM round_patient_reviews
  WHERE resolved_by_doctor_id IS NOT NULL GROUP BY round_id) x
WHERE r.id = x.round_id AND r.conducted_by IS NULL;
-- notes whose round_id holds a round's internal id instead of its publicId (check before running)
UPDATE notes n SET round_id = r.public_id FROM rounds r WHERE n.round_id = r.id;
```

## Errors

Every error uses the body `{"status", "error", "message", "timestamp"}`.

- A path no endpoint maps (e.g. a collection root with a trailing slash, or a wrong sub-path) → **404**
  `No endpoint <METHOD> <path>`. A wrong HTTP method on a mapped path → 405, unsupported content type → 415,
  malformed JSON → 400.
- ward-service unreachable during a charge-nurse check (round start, end, list) → 503. care-task-service unreachable while
  acknowledging or resolving → 503.
- Anything unexpected → 500 with a generic message; the exception is logged at ERROR with its stack trace.

## Environment variables

Copy `.env.example` to `.env` (gitignored) and fill in real values. `main()` loads `.env` into system properties;
plain environment variables work too.

| Variable | Purpose |
|---|---|
| `DB_USERNAME` | Postgres user (infra of careround-api-gateway: careround-postgres) |
| `DB_PASSWORD` | Postgres password |
| `JWT_PUBLIC_KEY` | RSA public key used to verify access tokens; same value in every service. PEM on one line, `|` for newlines |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka (infra of careround-api-gateway: careround-kafka) |

## Run

Needs the infrastructure of careround-api-gateway (`infra/bootstrap.sh`: Postgres, Kafka, Redis) and a `.env`.

```bash
./mvnw clean package -DskipTests && java -XX:+ExitOnOutOfMemoryError -jar target/careround-round-service-0.0.1-SNAPSHOT.jar
```

The whole system in containers: `careround-api-gateway/infra/up.sh`. After an `OutOfMemoryError` the service exits; its container is then started again.

**Database schema.** Flyway owns it (`src/main/resources/db/migration`); Hibernate only checks that it fits and the service does not start if it does not.
Change it with a new `V<n>__<what>.sql`, never by editing one that has run. A database from before Flyway is taken over as version 1 at the first start. Missing columns are no longer added by themselves: first run the last
version without Flyway once (`git log` before phase 12), with the manual SQL this README names, then this one.
If the service runs as a user who may not alter tables, set `DB_MIGRATION_USERNAME` and `DB_MIGRATION_PASSWORD` to the owner. Before the first start on an
empty database the owner has to run `ALTER DEFAULT PRIVILEGES GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO <service user>`. After that first start the owner
has to run `infra/full/audit-user.sql` from the gateway repository: without it the service user could change or remove audit entries.


Clients reach the REST API through the gateway on `http://localhost:8080`; the service port also works directly.

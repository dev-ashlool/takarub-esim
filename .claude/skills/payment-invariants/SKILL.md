---
name: payment-invariants
description: The non-negotiable money, state, webhook, ledger, risk and security rules for the Takarub payment-service. Load before designing, writing or reviewing any payment code; use as the review checklist.
---

# payment-invariants

Rules that must hold in `payment-service` at all times. Each rule has an ID, the reason
(often a lesson from the Fatora incident), how to check it in code, and the test that must
exist. Values marked `TBD` are not decided yet: never fill them in without the human.

Changing, weakening or removing a rule needs the human's explicit approval.

**Decided values (from the human, 2026-12-17)**
- Max sessions per order: **3** (initial; review impact on payment lifecycle before final).
- Session lifetime: **15 minutes** (initial; same review condition).
- Guest verification: **Email OTP**, behind an `OtpChannel` abstraction so SMS can be added
  later without architecture change. Email delivery provider and SMTP configuration: `TBD`.
- Hold review: **Admin** reviews `ON_HOLD` and decides to release or reject the risk hold;
  the admin does not mark a payment as succeeded (see S6a); the risk decision is stored
  separately from payment status, and rejection is not a refund (Option B); every action in `audit_log`;
  permissions designed so a `RISK_MANAGER` role can be added later.
- Sole human reviewer/approver: qusai.
- No new session for an order while its previous attempt is unresolved (`PENDING`, `UNKNOWN`
  or manual review).

---

## M: Money

**M1. Amounts are integer minor units.** `long` minor units (QAR has 2 decimals) in domain and
DB. Never `double`/`float`. `BigDecimal` only at the boundary (parsing/formatting), with
explicit scale. *Check:* grep for `double`, `float`, `Double` near amount/price; DB columns are
`BIGINT`. *Test:* property test round-trips format→parse for random amounts.

**M2. Amount always travels with currency.** A `Money(amountMinor, currency)` value type; no
bare numbers across layers. *Check:* method signatures. *Test:* mismatched currency comparison
throws.

**M3. Amount is computed server-side by the owning system.** The browser never supplies a
price. *Why:* Fatora attacker controlled the flow from the client. *Test:* request without
system API key is rejected; client-sent amount fields are ignored.

**M4. FX conversion is ours and recorded.** Sadad's checkout has no currency field (amount
assumed QAR; confirmation from Sadad `TBD`), so
USD→QAR happens in the Orchestrator before the form is built. Store original amount, QAR
amount and the rate on the intent. Rate source: `TBD`. Rounding rule: `TBD`.
*Test:* conversion uses the stored rate; amounts reconcile.

**M5. Provider fees are not silently netted.** Sadad returns `servicecharge`. How it is
recorded (separate ledger line or not): `TBD`.

## I: Intent before effect

**I1. No session without a `payment_intent`.** The intent (system, external order id, amount,
currency, idempotency key) is persisted before any Sadad form is built. *Why:* Fatora had no
order before the session. *Test:* building a form for an unknown intent fails.

**I2. One active session per order at a time (concurrency limit).** A new attempt only if the
previous one is terminal (`FAILED`/`EXPIRED`). *Check:* DB constraint or locked check.
*Test:* concurrent init calls create one attempt.

**I3. Max 3 sessions per order in total (lifetime limit),** counting every session ever opened
for the order, active or terminal; then the order is locked. This is different from I2: I2
limits how many sessions are open *at the same moment* (one), I3 limits how many the order may
*ever* open (three). Neither counts card tries inside one Sadad session; those are covered by
the per-order failure rule (K3). *Test:* 4th attempt rejected.

**I4. Session lifetime 15 minutes is a check trigger, not an automatic expiry.** When 15
minutes pass, the attempt is checked, not closed:
- If a Sadad transaction number is known: ask Sadad (`getTransaction`) and apply the confirmed
  status through the state machine.
- If Sadad says in progress: the attempt stays `PENDING` and keeps being polled. If the answer
  is missing or the call fails: `UNKNOWN`, kept polled. Neither becomes `EXPIRED`.
- If no transaction number is known (no webhook ever arrived), so Sadad cannot be asked:
  manual review, not `EXPIRED`. How "in manual review" is represented (it is not a payment
  state in S1): `TBD`.
- `EXPIRED` only with reliable confirmation from Sadad that no payment happened. A human
  decision alone never makes an attempt `EXPIRED`. Without that confirmation the attempt stays
  `UNKNOWN` or in manual review, and no new session is opened (decided 2026-12-17). See A3.
  Which Sadad response counts as reliable confirmation: `TBD`.

The values 3 and 15 minutes are initial and not final until their impact on the payment
lifecycle is reviewed. While an attempt is `PENDING`, `UNKNOWN` or in manual review, no new
session may be opened for that order (I2), to avoid a double charge; a new attempt is allowed
only after the previous one is resolved and confirmed (decided 2026-12-17). Open: Sadad's own
session lifetime is unknown (`TBD`), so a customer may still pay on Sadad's page after our 15
minutes (handled by S2).

**I5. Each attempt has a unique provider reference.** The Sadad `ORDER_ID` is the attempt id,
not the business order id, so every session maps to exactly one attempt.

## D: Idempotency

**D1. `Idempotency-Key` is required on every POST** to the Checkout API. Missing → 400.

**D2. Same key + same body → same stored response.** Same key + different body → 422.

**D3. Keys are scoped per calling system** (eSIM / PashaLine / PashaCards). Key TTL: `TBD`.

**D4. Every consumer of a payment event is idempotent.** Fulfillment (e.g. eSIM purchase from
LikeCard) happens at most once per intent even if the event is delivered twice.
*Test:* deliver `SUCCEEDED` twice → one fulfillment.

## S: State machine

**S1. Only allowed transitions.** `CREATED→PENDING`, `PENDING→{SUCCEEDED,ON_HOLD,FAILED,EXPIRED,UNKNOWN}`,
`UNKNOWN→{SUCCEEDED,ON_HOLD,FAILED}`, `SUCCEEDED→REFUNDED`, `ON_HOLD→{SUCCEEDED,REFUNDED}`. Anything else
throws. *Test:* property test over random event sequences never reaches an illegal state.
- Guard on `PENDING→ON_HOLD` and `UNKNOWN→ON_HOLD`: allowed only after reliable confirmation
  from Sadad that the payment succeeded (the same confirmation checks as S5), and then the
  risk check (S6). A payment attempt alone, or an unresolved status, never moves to `ON_HOLD`.
  *Test:* `ON_HOLD` is unreachable without a confirmed Sadad success.

**S2. Terminal states never change.** `FAILED`, `EXPIRED`, `REFUNDED` are final. A late success
on a terminal state raises an alert and goes to manual review (the customer was charged).

**S3. Optimistic locking.** Every transition uses the `version` column; webhook and poller
racing → exactly one wins. *Test:* concurrent transition test.

**S4. Unknown means `UNKNOWN`, never `FAILED`.** Timeouts, unexpected provider statuses,
parse errors → `UNKNOWN`, resolved by polling. *Why:* `FAILED` invites a double charge;
`SUCCEEDED` gives goods away unpaid.

**S5. Only the Orchestrator sets `SUCCEEDED`, and only after all of these pass:**
- webhook checksum verified (constant-time). After this, the webhook's own fields
  are trusted as sent by Sadad;
- webhook `merchantId` equals the configured merchant id;
- webhook `websiteRefNo` equals the attempt id;
- webhook `isTestMode = 0` in production;
- `getTransaction` (queried with the webhook's `transactionNumber`) has
  `transactionstatusId = 3`;
- `getTransaction` amount and webhook `txnAmount` both equal the intent amount
  (gross vs net of `servicecharge`: `TBD`).

Without a verified webhook (poller-only path), attempt id, merchant and test mode
cannot be verified: the attempt does not become `SUCCEEDED` and goes to manual review.
No check is ever skipped.

The five webhook fields used above (`transactionNumber`, `merchantId`, `websiteRefNo`,
`isTestMode`, `txnAmount`) are covered by the checksum by inference from Sadad's rule
"all body fields except `checksumhash`" (webhook guide; Integration guide p.3), not from a
separate field list in the documents. Numeric value representation in the checksum string:
`TBD`. Sandbox test 13 (sadad-provider §10) must pass before go-live.

**S6. Suspicious success goes `ON_HOLD`,** not `SUCCEEDED`: success on an order with failures
above threshold (`TBD`), from a blocklisted subject, or flagged by the Risk Engine.

**S6a. The admin decides the risk hold; the Orchestrator decides payment success.**
- The admin's decision is a *risk review decision* (release the hold, or reject it), recorded
  with actor, reason and time in `audit_log` (A1). It is not a payment state change.
- On release, the Orchestrator re-runs the S5 checks and only then moves `ON_HOLD →
  SUCCEEDED`. If S5 fails, the payment does not succeed, whatever the admin decided.
- No new payment state (such as `REJECTED`) is added without the human's approval.
- **Rejection is represented separately from payment status (decided 2026-12-17, Option B).**
  The review decision is stored in its own field or table (proposed `hold_decision`:
  `PENDING_REVIEW` / `RELEASED` / `REJECTED`, with reviewer, reason and time; exact names and
  field-vs-table `TBD`), separate from the payment state machine.
- A rejection does **not** change payment status and does **not** mean `REFUNDED`. The intent
  stays `ON_HOLD`, nothing is fulfilled, and the refund is a separate, audited action. Status
  becomes `REFUNDED` only after the refund is executed and confirmed as successful (L2, P3).
- The architecture doc must not let an admin move a payment to `SUCCEEDED` directly; only the
  Orchestrator does, under S5 (decided 2026-12-17; doc correction tracked with the
  architecture update).

## W: Webhooks and callbacks

**W1. Verify the checksum before anything else,** on the exact received values, with a
constant-time compare (`MessageDigest.isEqual`). Invalid → 401, store as suspicious, increment
Risk Engine counter. *Why:* the old Fatora webhook was open without a signature.

**W2. Store raw before processing (inbox).** Raw body into `provider_events` first; processing
happens in a worker. *Test:* crash after store → event processed on restart.

**W3. Dedupe.** Unique key on `(provider, dedupe_key)`. Sadad's documented webhook has no
event id or timestamp (Integration guide p.2-3, webhook guide). Proposed dedupe key
(our design, not from Sadad): `transactionNumber + ":" + transactionStatus`.
Whether Sadad resends webhooks, and whether each card try gets a new
`transactionNumber`: `TBD`.

**W4. Acknowledge fast** with exactly what the provider expects (Sadad: HTTP 200 and
`{"status":"success"}`), before heavy work.

**W5. Order-independence.** A `FAILED` after `SUCCEEDED` (or any reordering) cannot corrupt
state; S1/S2 guarantee it. *Test:* shuffled event sequences.

**W6. No replay trust.** Sadad webhooks carry no timestamp. A valid but replayed webhook must
not cause a second effect: guaranteed by W3 + S2 + D4, and by S5's server-side confirm.

**W7. The return/callback URL is display-only.** It never changes payment state, even with a
valid checksum. State changes come only from webhook + `getTransaction` or the poller.

**W8. Dev/test endpoints are off in production.** e.g. eSIM
`takarub.commerce.dev-payment-verification.enabled=false`; `FakePaymentVerifier` not active;
`isTestMode=1` events rejected in production.

## O: Outbox and fulfillment

**O1. The `SUCCEEDED` event to the owning system is written in the same DB transaction** as the
state change (transactional outbox), then relayed. No dual writes.

## L: Ledger

**L1. Append-only.** No `UPDATE`/`DELETE` on `ledger_entries`; corrections are new lines.
*Check:* repository exposes insert only; DB user lacks update/delete on that table if possible.

**L2. Refunds never exceed captured.** Sum of refunds ≤ charge per intent. Sadad's
`refundTransaction` documents no amount field; whether partial refunds exist is `TBD`.
How a refund is confirmed is `TBD`: the `refundTransaction` success sample shows
`isRefund: false`. No intent becomes `REFUNDED` without a reliable confirmation from Sadad.

**L3. Ledger totals equal the provider statement** for any closed period.

## R: Reconciliation

**R1. Daily, both directions:** in Sadad not in ours, in ours not in Sadad, amount/status
mismatches. Uses `listTransactions` (filter format `TBD`).

**R2. Mismatch → alert, never auto-correct money.** A human decides every correction.

## K: Risk and anti-card-testing

**K1. Risk check before every session** → `ALLOW` / `CHALLENGE` / `BLOCK`, logged with reason
in `risk_events` (ALLOW included).

**K2. Three checkpoints:** before session (Risk Engine), at provider (Sadad limits, `TBD`),
after (webhook counters).

**K3. Velocity per user, IP, device, order.** Thresholds: `TBD` (initial proposals in the
architecture doc, set by the human). Thresholds live in config/DB, not code.

**K4. Failure-ratio circuit breaker** per provider and per system, opens automatically and
alerts; reopening is manual by an admin. Threshold `TBD`.

**K5. Manual kill switch** per provider/system, no deploy: the `kill_switches` table in MySQL,
read every 5 seconds; the config lists stay as a backup, and checkout stops if either says so. If the
table was never read since start, checkout stops (fail closed); a failed read keeps the last value.
Every change, by hand in SQL too, is written to `audit_log` by DB triggers (A1).
(Shlool, 25 Dec 2026, decision log row 29.)

**K6. Redis unavailable: counts fall back to MySQL** (`risk_events`, same thresholds, indexed
columns), with an alert. If MySQL is unavailable too, no session opens (503). Never "allow all".
(Shlool, 25 Dec 2026, decision log row 27; replaces "fail closed for guests".)

**K7. Sadad's documents define no decline-reason codes.** Webhook failure is shown only
as `message = failed` and `transactionStatus = 2`, with no reason field. The callback has
`RESPCODE` (1 = success, any other = failed; other values undocumented, `TBD`) and
`RESPMSG`, and the callback is display-only (W7).
Rules rely on counts and ratios. Store `RESPCODE`/`RESPMSG`/`message` raw.

**K8. Guest checkout requires Email OTP** before a session; the verified email is the guest's
risk identity; guest limits are lower than registered (`TBD`).
- Delivery goes through an `OtpChannel` abstraction (email now, SMS possible later).
- Email delivery provider: `TBD`. SMTP configuration: `TBD`. No provider, free service or
  credentials are assumed or written anywhere until the human decides.
- To be reviewed and approved before implementation (`TBD`): code lifetime, resend policy
  and cooldown, max verification attempts, lockout/blocking policy after failures.

## P: Provider calls

**P1. Short explicit timeouts;** a timeout on anything that may move money → `UNKNOWN`.

**P2. Per-provider technical circuit breaker** (Resilience4j).

**P3. No blind retries of money-moving calls** (refund). Retry only reads
(`getTransaction`, `listTransactions`).

## X: Secrets, data and edge

**X1. No secret in code, config files in git, or logs.** Secret key, access token, DB
passwords come from env/secrets manager. Log redaction for `secretKey`, `Authorization`,
`signature`, `checksumhash`.

**X2. Card data never touches our servers** (hosted page). Never log customer email/phone in
full.

**X3. Client IP only from `CF-Connecting-IP`,** never from the request body.

**X4. Turnstile verified server-side.** **Origin accepts only Cloudflare IPs.**

## A: Audit and jobs

**A1. Every human action** (refund, release/reject hold, unblock, kill switch, breaker reset,
manual review notes or decisions) writes `audit_log` (actor, action, target, reason, time).
Admin-only endpoints. An admin action never bypasses S5: releasing a hold is a request to the
Orchestrator, not a success.

**A2. Two instances never process the same row.** A job that takes rows (inbox, outbox) may run on
every instance and claims its rows with `FOR UPDATE SKIP LOCKED`. ShedLock is only for a job that
must run on one instance at a time. (2 Jan 2027, decision log row 78; replaces "scheduled jobs run
on one instance".)

**A3. Nothing becomes `EXPIRED` without asking Sadad first** when a provider reference exists.
When none exists, or Sadad cannot confirm, the attempt stays `UNKNOWN` or in manual review
(see I4); a human cannot expire it without Sadad's confirmation.

---

## Review checklist (use in pay-workflow step 5)
For each touched area, list each ID with PASS / FAIL / N/A and evidence (file:line).

## Sources
xtilyn/payment-invariants (structure, intent-before-effect), stripe/ai (idempotency and
webhook practices), hookdeck/webhook-skills (raw body, constant-time compare), trailofbits
property-based-testing, and the payment-service architecture doc.

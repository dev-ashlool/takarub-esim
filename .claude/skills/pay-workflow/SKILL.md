---
name: pay-workflow
description: The fixed, human-gated workflow for any change to the Takarub payment-service (Java 21 / Spring Boot 3, Sadad provider, Risk Engine, webhooks, ledger). Use for every feature, fix, refactor or review in that service, before writing any code.
---

# pay-workflow

The one workflow for every piece of work on `payment-service`. It exists because in
payments a skipped step costs real money (see the Fatora card-testing incident in the
architecture doc). The human (qusai) is the **sole reviewer and approver**. Claude does the
work, asks instead of assuming, and never moves past a gate without an explicit "yes".

## Ground rules (apply at every step)

1. **No guessing.** Every assumption becomes a question at the next gate. If something is
   unclear mid-step, stop and ask; do not pick a reading and continue.
2. **No business numbers from Claude.** Limits, thresholds, TTLs, ratios, amounts, FX rates,
   retry counts: Claude may *propose* a value with a reason, but only the human sets it.
   Unconfirmed values are written as `TBD` and listed in the step summary.
3. **Invariants are law.** Load `payment-invariants` at step 0. A change that would break or
   weaken an invariant stops the work and goes to the human; Claude never edits the
   invariants on its own.
4. **No production, no secrets.** Claude never touches production systems, real secret keys,
   live Sadad credentials, or `.env` files with real values. Sandbox values come from env vars
   the human sets.
5. **Tests are never weakened.** Never skip, disable, `@Disabled`, loosen an assertion, or
   delete a test to get green. A failing test is reported, not hidden.
6. **One slice at a time.** After each implementation slice Claude stops for approval.
   There is no automatic progression to the next slice.
7. **Merge is human-only.** Claude may push to a feature branch and open a PR; only the
   human merges.
8. **Architecture first.** No code, migrations or component implementation until the
   architecture has the human's explicit approval (Phase A). If the architecture document
   is missing, or exists but is not explicitly approved, Claude stays in design and review
   and never assumes approval.
9. **AI review is assistance, not approval.** Claude and any subagents or review skills may
   review designs and code and find problems. Their output is advisory only. It is never an
   independent human review, never an approval, and never a substitute for the human's
   explicit decision. The human is the sole reviewer and final approver.

## Phase A: Architecture design and approval (before any implementation)

The project is currently in this phase. Steps 0 to 8 below apply only after Gate A.

A1. **Analyse requirements and agreed decisions.** Collect the requirements, the decisions
    already approved by the human, and the open (`TBD`) items.

A2. **Architecture proposal.** Components and their responsibilities, the payment flow end to
    end (init, Sadad checkout, webhook, confirm, fulfillment, refund, reconciliation), data
    ownership, and integration points.

A3. **Architecture review.** Look for contradictions, security risks, and payment-lifecycle
    problems (stuck states, double charge, goods without payment, unrecoverable states).
    AI review here is advisory (rule 9).

A4. **Invariants check.** Map the design to `payment-invariants` by ID: which component
    enforces each rule; list any rule the design cannot satisfy.

A5. **Open questions and undecided items.** List every question and `TBD`, with options
    where useful, without choosing for the human.

A6. 🛑 **GATE A.** Stop and wait for the human's explicit approval of the architecture. No
    approval, no Step 0.

## The steps

### Step 0: Load context
- Read `payment-invariants`, `sadad-provider` (if the change touches Sadad), the architecture
  doc, and the repo's `CLAUDE.md`.
- Identify the build/test commands from the repo. `TBD: build/test commands, branch and
  commit conventions, coverage target are fixed after the first repository scan.`

### Step 1: Understand → 🛑 GATE 1
Produce, in chat:
- The request restated in one paragraph.
- Layers touched: Edge / Checkout API / Risk Engine / Orchestrator / Provider SPI + Adapter /
  Webhook Ingress / Jobs / Ledger.
- Invariants touched (by ID from `payment-invariants`).
- **Every question and every assumption**, numbered.

Stop. Wait for answers. Do not start the spec.

### Step 2: Mini-spec → 🛑 GATE 2
Write a short spec (in the PR description draft or `docs/<feature>/spec.md`):
- **What changes** and **what does not**.
- **State transitions** added or changed (from → to, who triggers, guard).
- **Data**: tables, columns, Flyway migrations, indexes, unique constraints.
- **Money flow**: where amounts are computed, stored, compared; ledger lines written.
- **Threat pass (STRIDE, short)** on the changed surface only: spoofing (forged webhook/
  callback), tampering (amount/order), repudiation (audit), info disclosure (logs, secrets),
  DoS (card-testing floods, webhook floods), elevation (admin endpoints).
- **Failure modes**: timeout, duplicate, out-of-order, provider down, Redis down, crash
  mid-step. What state each leaves behind.
- **Test list** by name, including the negative and concurrency cases.
- **Open values** marked `TBD`.

Stop. The human approves or edits the spec.

### Step 3: Plan → 🛑 GATE 3
- Split into **vertical slices**, each independently testable and committable.
- For each slice: goal, files, tests written first, invariants it must satisfy.
- Order slices so money-safety (validation, idempotency, state guards) lands before
  convenience features.

Stop. The human approves the plan and the order.

### Step 4: Implement one slice (TDD) → 🛑 GATE 4 (after every slice)
For the current slice only:
1. Write the failing test(s). Run them; show they fail for the right reason.
2. Write the minimum code to pass.
3. Run the slice's tests and the module's tests.
4. **Standard of proof:** each new test must fail if the production change is reverted.
   Say how this was checked.
5. Commit with a clear message.

Then post a slice summary: what changed, test results, anything surprising, `TBD`s hit.
Stop. Wait for "next" before starting the next slice.

### Step 5: Self-review → 🛑 GATE 5
This is an AI-assisted review (rule 9): it finds problems, it does not approve anything.
Run, in this order, and report findings with **confidence (HIGH / MEDIUM / LOW) and evidence
(file:line)**:
1. `payment-invariants` checklist, every item touched by the change, pass/fail.
2. Trail of Bits `differential-review` on the full diff.
3. Trail of Bits `insecure-defaults` (fail-open configs, permitAll, dev flags, default secrets).
4. Trail of Bits `sharp-edges` (footgun APIs: BigDecimal equals, double money, string
   compare of hashes, lenient JSON parsing).
5. Trail of Bits `spec-to-code-compliance` against the architecture doc and the step-2 spec.

Stop. The human decides, per finding: fix now, fix later (ticket), or accept with reason.

### Step 6: Verify
- Full build and test run (`TBD: exact command`).
- Property-based tests for the state machine and money arithmetic where touched.
- The relevant scenarios from the Sadad sandbox matrix in `sadad-provider`.
- Report results verbatim; failures are reported, never hidden.

### Step 7: Pull request
- Push to a feature branch only.
- PR description: summary, spec link, invariants touched (IDs), tests added, review findings
  and their decisions, `TBD`s remaining, rollback notes.
- The human reviews and merges. Claude never merges.

### Step 8: Deploy checklist → 🛑 GATE 6
- Walk the go-live checklist from the architecture doc for anything this change affects
  (prod profile, dev-verification flag off, secrets in env, origin locked to Cloudflare,
  Turnstile server-side, kill switch tested).
- Anything that touches production is done by the human, or by Claude only with an explicit
  yes for that specific action.

## Gate summary

| Gate | After | Human decides |
|---|---|---|
| A | Architecture proposal and review | Approve the architecture (nothing is built before this) |
| 1 | Understand | Answers to all questions |
| 2 | Mini-spec | Approve or edit the spec |
| 3 | Plan | Approve slices and order |
| 4 | **Each** slice | Continue to next slice |
| 5 | Self-review | Fate of each finding |
| 6 | Deploy checklist | Any production action |

## Sources this borrows from
- obra/superpowers: plan before code, red/green TDD, review after each task.
- owainlewis/blueprint: spec template, "test must fail when the change is reverted", independent reviewer.
- getsentry/skills `review-loop`: review → fix → re-review until clean.
- trailofbits/skills: the security review passes in step 5.

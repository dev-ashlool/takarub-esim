---
name: sadad-provider
description: Everything needed to build, test or review the SadadAdapter in the Takarub payment-service: Sadad web checkout form, signature and checksum rules, webhook and callback handling, server API (login, getTransaction, listTransactions, refund), status mapping and sandbox test matrix.
---

# sadad-provider

Sadad (Qatar) is the first provider behind the payment-service Provider SPI. **Only
`SadadAdapter` knows Sadad exists.** No business or risk logic here; that lives in the
Orchestrator and Risk Engine. Follow `payment-invariants` for everything else.

Source documents (from Sadad, Dec 2026): Integration guide, signature guide
(`sadad_signature_webcheckout.pdf`), callback parameters, webhook guide, demo HTML, and the
server API reference shared on 2026-12-16. Items Sadad has not answered are `TBD`.

## 1. SPI mapping

| SPI method | Sadad mechanism |
|---|---|
| `initiate` | Build signed HTML form fields for `POST https://sadadqa.com/webpurchase` (browser submits it) |
| `parseWebhook` | Verify `checksumhash` on the JSON webhook, map to a provider event |
| `fetchStatus` | `GET /api/transactions/getTransaction` with `transactionno` |
| `refund` | `POST /api/transactions/refundTransaction` with `transactionnumber` (no amount field documented; partial refunds `TBD`, see §7) |
| `listTransactions` | `GET /api/transactions/listTransactions` (filter format `TBD`) |

## 2. Keys and modes
- Secret key is generated in `https://panel.sadad.qa` → Online Payments → Payment Gateway, per
  **domain**. Test key → sandbox checkout; live key → live checkout.
- Key per domain (eSIM / PashaLine / PashaCards): `TBD`. Design config as
  `sadad.merchants[<system>] = {merchantId, website, secretKeyEnv}` so either answer works.
- Secrets only from env (`SADAD_SECRET_KEY_<SYSTEM>`); never logged.

## 3. Web checkout form (`initiate`)

Fields (Appendix A of the integration guide):

| Field | Rule |
|---|---|
| `merchant_id` | Sadad merchant id, 7 digits |
| `WEBSITE` | Domain without scheme, e.g. `www.example.com`; must match the key's domain |
| `TXN_AMOUNT` | QAR, exactly 2 decimals, e.g. `200.00` (format from minor units, never from double) |
| `ORDER_ID` | **Our attempt id** (unique per session), alphanumeric |
| `CALLBACK_URL` | Full `https://` URL; browser return, display-only |
| `MOBILE_NO` | Digits only with country code, e.g. `97455556666` |
| `EMAIL` | Customer email |
| `txnDate` | `YYYY-MM-DD HH:mm:ss` (timezone `TBD`, to be confirmed by Sadad) |
| `VERSION` | `1.1`, documented for multiple products (signature guide, "Additionally"); when sent it is part of the signature (demo page). Sending it for a single product: `TBD`. No value 2.1 exists in any Sadad document. |
| `SADAD_WEBCHECKOUT_PAGE_LANGUAGE` | Optional `eng` / `arb`; if sent it **must** be in the signature |
| `productdetail[n][order_id/amount/quantity]` | Sent in the form, **excluded** from the signature |
| `signature` | See §4 |

Our currency: Sadad has no currency field. Conversion USD→QAR happens in the Orchestrator
before `initiate` (rate source `TBD`, see payment-invariants M4).

## 4. Signature algorithm (outgoing form)

```
signature = hex( SHA-256( secretKey + v1 + v2 + ... + vn ) )
```
- Take every form field **except** `signature` and `productdetail[...]`.
- Sort by **parameter name, ordinal (ASCII) order**: uppercase names come before lowercase
  (`CALLBACK_URL, EMAIL, MOBILE_NO, ORDER_ID, SADAD_WEBCHECKOUT_PAGE_LANGUAGE, TXN_AMOUNT,
  VERSION, WEBSITE, merchant_id, txnDate`). Use `TreeMap` with natural `String` order, not a
  case-insensitive comparator.
- Concatenate the **values only**, no separators, prefixed by the secret key. UTF-8.
- Lowercase hex.

It is a secret-prefix hash, **not HMAC**. Do not "upgrade" it to HMAC; Sadad will reject it.

**Test vector (from Sadad's public signature guide, sample secret):**
```
secretKey   = T1ds45#sGQfkodf5
CALLBACK_URL= https://www.example.com/callback
EMAIL       = example@gmail.com
MOBILE_NO   = 77778888
ORDER_ID    = 1002
TXN_AMOUNT  = 200.00
WEBSITE     = www.example.com
merchant_id = 1234567
txnDate     = 2022-01-15 20:12:40
expected    = 800b260a628caf0eb1cf76afec63acf58bd7e455808a3547525b8014c6a1892d
```
(Verified independently on 2026-12-17.) This must be a unit test. Note: the demo HTML page's
displayed hash text is stale; the value in its form field is the correct one.

## 5. Webhook (`parseWebhook`)

- Configured in the panel (Payment Gateway → Webhook), plus an email Sadad alerts after
  **3 consecutive failed deliveries**.
- `POST`, `application/json`. Endpoint: `/webhooks/sadad`.
- Sent once the customer pressed Pay (or authenticated Apple/Google Pay), even if they close
  the browser. Whether each card try inside one session produces its own webhook is `TBD`
  (seen in the Fatora incident with another provider; not stated in Sadad's docs).

Body fields: `invoiceNumber` (invoice flows only), `isTestMode` (1 = test), `merchantId`,
`message` (`success`/`failed`), `transactionNumber` (Sadad id, `SD...`), `transactionStatus`
(1 in progress, 2 failed, 3 success), `txnAmount` (int or float), `websiteRefNo` (our
`ORDER_ID` = attempt id), `checksumhash`.

**Checksum verification:**
1. Read the **raw body**; parse with a parser that preserves each value's original text.
2. Remove `checksumhash`; keep its value.
3. Sort remaining keys ordinally; concatenate the **values as received** (no reformatting:
   `5` stays `5`, `5.0` stays `5.0`) prefixed with the secret key.
4. SHA-256 hex; compare with `MessageDigest.isEqual` (constant time).
5. Mismatch → 401 and suspicious-event counter.

Then: reject `isTestMode=1` in production; check `merchantId`; store raw in inbox with dedupe
key `transactionNumber:transactionStatus`; respond **HTTP 200 with body
`{"status":"success"}`** exactly.

Webhook validity is not enough to succeed: the Orchestrator calls `fetchStatus` (§6).

Open: nested/array values in the JSON and how they are stringified for the checksum `TBD`;
webhook retry policy (whether Sadad retries on non-200, how often, for how long) `TBD`; the docs
only state the alert email after 3 consecutive failures. Event id / timestamp: none in the
documented payload; whether any exists `TBD`.

## 6. Callback (browser return)
POST to `CALLBACK_URL` with `website_ref_no, transaction_status, transaction_number, MID,
RESPCODE (1 = success), RESPMSG, ORDERID, STATUS (TXN_SUCCESS / TXN_FAILED / FAILED),
TXNAMOUNT, checksumhash`. Verify the checksum the same way (all POST params except
`checksumhash`, ordinal key order). **Display only**: show "confirming" and poll our
`GET /v1/payments/{id}`. Never change state from it.

## 7. Server API

Base URL: sandbox `https://api-sandbox.sadad.qa/api`; production `TBD`.

| Call | Request | Notes |
|---|---|---|
| `POST /userbusinesses/login` | `{sadadId, secretKey, domain}` | Returns `accessToken`. 401 `Invalid credentials !`. Token TTL `TBD`: cache in memory, refresh on 401 once. |
| `GET /transactions/getTransaction` | `transactionno` | Header `Authorization: <token>`; exact format (with or without `Bearer`) `TBD`, the docs show the raw token. Query vs body for a GET `TBD`. 404 `Transaction not found`. |
| `GET /transactions/listTransactions` | filter `TBD` | 400 `Please provide valid filter`. Need: filter by date range and by `website_ref_no`. |
| `POST /transactions/refundTransaction` | `{transactionnumber}` | No amount field documented; partial refunds `TBD`. Money-moving: never auto-retry. |

Out of scope (not used by payment-service): withdrawal requests, invoices.

Fields used from transaction responses: `transactionstatusId` / `transactionstatus.name`,
`amount`, `servicecharge` (handling `TBD`), `refundcharge`, `isRefund`, `website_ref_no`,
`invoicenumber`, `transactionmode.name`, `transactiondate`.

**Poller gap:** `getTransaction` needs Sadad's `transactionno`, which we only learn from the
webhook. If no webhook ever arrives, recovery depends on `listTransactions` filtering by
`website_ref_no` or date (`TBD`). Until then, expiry of attempts with no known transaction
number goes to manual review, not silently `EXPIRED`.

## 8. Status mapping

| Sadad | Ours |
|---|---|
| `transactionStatus` / `transactionstatusId` = 3 (SUCCESS) | candidate `SUCCEEDED` (Orchestrator decides, may be `ON_HOLD`) |
| 2 (failed) | `FAILED` |
| 1 (in progress) | `PENDING` |
| `isRefund=true` | `REFUNDED` only with a reliable refund confirmation from Sadad (see below; meaning of `isRefund` `TBD`) |
| anything else, missing, timeout, 5xx | `UNKNOWN` |

No decline codes exist; store `RESPCODE`/`RESPMSG`/`message` raw for investigation.

How a refund is confirmed is `TBD`: the `refundTransaction` success sample shows
`isRefund: false`. No intent becomes `REFUNDED` without a reliable confirmation from Sadad.

## 9. Resilience
- Timeouts: connect / read values `TBD` (set by the human).
- Resilience4j circuit breaker per provider; reads retried with backoff, refunds never.

## 10. Sandbox test matrix (all must pass before go-live)
1. Successful payment → webhook verified → `getTransaction` confirms → `SUCCEEDED` → one fulfillment.
2. Declined card → `FAILED`; counters increment.
3. Several card tries on one session → several webhooks → per-order failure rule fires.
4. Duplicate webhook → one effect.
5. Out-of-order (failed after success) → state unchanged.
6. Tampered `txnAmount` or `checksumhash` → 401, no state change.
7. Amount mismatch between intent and `getTransaction` → no success, alert.
8. `isTestMode=1` against prod profile → rejected.
9. Success arriving after `EXPIRED` → alert + manual review.
10. Sadad API timeout during confirm → `UNKNOWN` → poller resolves.
11. Callback tampered → display only, state unchanged.
12. Full refund → `REFUNDED`, ledger line, audit entry.
13. Signature unit test with the §4 vector; checksum test with a captured sandbox webhook.

## 11. Open questions for Sadad (`TBD` until answered)
1. Production API base URL.
2. Access token TTL.
3. `listTransactions` filter format (date range, `website_ref_no`).
4. `getTransaction`: query param or body; `Authorization` format.
5. Partial refunds supported?
6. One key per domain, or one account across eSIM / PashaLine / PashaCards domains?
7. 3-D Secure enforced on all cards?
8. Max card attempts per checkout session; can we set it?
9. Sadad-side velocity / geo rules?
10. Session lifetime on their side; can a session be cancelled?
11. Webhook retry policy; is there any stable event id or timestamp?
12. `txnDate` timezone; `servicecharge` settlement and whether it appears in reports.
13. Does `getTransaction` return `website_ref_no` for web checkout transactions? Does it
    include the merchant id and a test-mode flag?
14. Is `amount` in `getTransaction` the gross amount paid, or net of `servicecharge`?
15. Should `VERSION=1.1` be sent for a single-product order?
16. Is `SADAD_WEBCHECKOUT_PAGE_LANGUAGE` case-sensitive ("eng" in the guide, "ENG" in the demo)?
17. How do we confirm that a refund succeeded? The `refundTransaction` sample shows
    `isRefund: false`.
18. What `RESPCODE` values exist besides 1, and what do they mean?
19. Does Sadad retry a webhook after a failed delivery (how often, for how long)? Does each
    card attempt within one checkout session get its own `transactionNumber`?

## Sources
Sadad documents listed above. Structure borrowed from PaymobAccept's official integration
skill (onboarding questions, verification walkthrough) and hookdeck/webhook-skills
(per-provider verification guide).

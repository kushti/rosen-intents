# Phase 1 — Centralized Monero Oracle

**Status:** implemented, 2026-10-25; node-backed chain lookup added
2026-11-01. `:contracts`, `:oracle-monero`, and the `:monero-verifier` suite
are green; the key ceremony + oracle mint tooling is in
`phase-1-deployment.md`. Remaining: the manual mainnet runbook (§6) and the
PostgreSQL `WatchStore` (the in-memory store is the pilot default). (The p2p vault scripts and the vault-release
tests were removed from this repo on 2026-10-25 — owner decision: they are
not needed here; the vault is p2pgate's and its own suite covers it.)
As-built deviations from this plan: the HTTP
status mapping for the rejection codes (404/410/400/409/202, plus
`broadcast_failed`→502 for the §4.5 retryable path); the watch entry carries
one extra field, `inclusionBlockHash`, which the reorg watcher compares;
`REORGED` entries reject further attestations until re-registered; §5.2's
"quoteExpiry consistent with expiresAt" is `now < expiresAt <= quoteExpiry`;
the poster tops the oracle box up to a nominal 0.01 ERG from the operator
input; Ergo network is hardcoded mainnet in `Poster`.
**Parent plan:** `monero-cash-to-xmr-plan.md` §4.
**Depends on:** `phase-0-monero-encoding.md` (implemented 2026-10-24 — the
`oracle-monero` module and frozen vectors), `monero-oracle.md` §4
(verification procedure), `monero-view-keys-and-payment-proofs.md` (proof
model), p2pgate `specs/oracle-integration.md` (the USDT oracle this mirrors).
**Scope:** one trusted oracle that turns a Monero payment into an Ergo
attestation box a p2pgate vault releases against. Testing happens on **both
mainnets** (owner decision, 2026-10-24 — same as p2pgate's mainnet-first
default), with small capped amounts. Phase 1 ends with the
parent plan's definition of done: **a Monero mainnet payment produces an
Ergo mainnet attestation box that a p2pgate vault releases against, with no
view key and no full address on chain.**

**Out of scope:** the attestor quorum and its contracts (`monero-oracle.md`
§5, phase 4); the cash→XMR deal flow, deal terms in the backend, and UX
(phase 2); the guard threshold (phase 3); view keys anywhere
(`monero-view-keys-and-payment-proofs.md` §7.5 — `check_tx_proof` is the only
verification primitive); any new ErgoScript.

**Trust model, stated up front.** The oracle is **trusted**, period. Its NFT
is the entire phase-1 trust root (p2pgate `specs/oracle-integration.md` §3.1);
its key holds the NFT; its operator is assumed to run the verification
pipeline honestly. Nothing in this phase is trustless, and no document or UI
may say otherwise.

---

## 1. Where the pieces live

Owner decision (2026-10-24): **everything is built in this repo**
(`~/ergo/intents`); p2pgate is not modified. Phase 1 follows that split:

| Piece | Repo | Module / path |
|---|---|---|
| Encoding (phase 0) | `~/ergo/intents` | `:oracle-monero` (done) |
| **Verifier service (this phase)** | `~/ergo/intents` | **`:monero-verifier` (new)** |
| Oracle contract | `~/ergo/intents` | `contracts/src/main/ergoscript/oracle.es` — **vendored unchanged** from p2pgate (source: `~/ergo/p2pgate/contracts/src/main/ergoscript/oracle.es`) |
| Contract tests for the Monero oracle | `~/ergo/intents` | `contracts/src/test/.../MoneroOracleSpec.kt` |

The verifier consumes `:oracle-monero` in the same Gradle build. The contract
module vendors `oracle.es` byte-identically from p2pgate with a source header;
the normative original stays in p2pgate, and any upstream change must be
re-vendored deliberately. (The p2p vault scripts were vendored initially and
removed on 2026-10-25 — owner decision: not needed here; the vault is
p2pgate's and its own suite covers it.)

No vault change is needed anywhere: since 2026-10-03 the vault pins the oracle
NFT per box (FUNDED `R7`, copied to the PAYMENT_PROVEN box's `R9`), so a Monero
vault is an ordinary vault whose funding carries the Monero oracle's NFT id.
The parent plan's file map still lists a `ContractParams.kt` modification;
that entry predates the per-box pin refactor and is dropped.

```
        phase 0 (done)                phase 1 (this plan)
  ┌────────────────────┐     ┌───────────────────────────────────┐
  │ :oracle-monero     │     │ :monero-verifier (intents)        │
  │ decode/hash/msgs   │────▶│ watch set → verify → event DB      │
  └────────────────────┘     │  → poster ──┐                     │
                             └─────────────│─────────────────────┘
                                           ▼ spend + recreate, R4 = dealId
                             ┌───────────────────────────────────┐
                             │ Ergo: Monero oracle box            │
                             │ oracle.es, own NFT + key           │
                             └───────────────────────────────────┘
                                           ▲ data input, NFT + R4 check
                             ┌─────────────┴─────────────────────┐
                             │ p2pgate vault (R7 = MONERO NFT)    │
                             │ releases USE to the seller         │
                             └───────────────────────────────────┘
```

---

## 2. On-chain work (p2pgate)

### 2.1 The contract is already written

`oracle.es` is asset-agnostic: `proveDlog(decodePoint(ORACLE_KEY))` plus NFT
preservation into `OUTPUTS(0)`; `R4` is any 32 bytes. The Monero oracle is a
**second deployment** with its own parameters:

- `MONERO_ORACLE_KEY` — 33-byte compressed secp256k1 point;
- `MONERO_ORACLE_NFT_ID` — a freshly minted singleton NFT.

The USDT oracle keeps its own NFT, key and box. A vault's `R7` selects the
oracle, so a USDT attestation can never release an XMR vault and vice versa —
the property rests on the vault's existing per-box NFT check (covered by
p2pgate's own vault suite) and on the two NFT ids being distinct.

### 2.2 Key ceremony and NFT mint

- Generate the oracle signing key offline; store it in a passphrase-encrypted
  keystore file (AES-256-GCM, PBKDF2-HMAC-SHA512 — the p2pgate `tui/buyer`
  `KeyVault` pattern); the passphrase enters the verifier via an environment
  variable, never a file. An HSM is the documented upgrade, not a phase-1
  requirement.
- Mint the singleton NFT on Ergo **mainnet** (the pilot network, per the
  owner decision to test on mainnet with capped amounts).
  A small minting utility or manual transaction; record the token id.
- Create the oracle box: proposition = `oracle.es` compiled with the two
  Monero params, `tokens(0) = (MONERO_ORACLE_NFT_ID, 1)`, a nominal ERG value.
- Publish the NFT id; it becomes the deployment descriptor that XMR vault
  funding puts in `R7`, and a config value for the verifier (§4.1).

The verifier never compiles scripts. It is configured with the oracle box's
id and serialized proposition bytes (hex), produced once by the p2pgate
compile path at deployment time.

### 2.3 Contract tests (in this repo)

The `~/ergo/intents/contracts/` Gradle module (sigma-state 6.0.6 + ergo-appkit
6.0.1 test harness, the p2pgate contracts-module pattern) vendors `oracle.es`
byte-identically from p2pgate, plus the minimal fixture pieces (compile
bridge, box/tx builder, prove/verify driver) needed to drive it. `MoneroOracleSpec`
runs the oracle matrix against the Monero (key, NFT) pair:

- rotation preserving the NFT passes; increased value passes; spend by the
  wrong key fails; spend without the oracle signature fails; NFT loss fails.

The vault-side checks (a vault pinned to the Monero NFT releasing via path C,
cross-oracle confusion) are **not** replicated here: the vault is p2pgate's
contract, unchanged, and p2pgate's own suite covers it; the deployment-level
evidence is the §6 runbook.

---

## 3. Bindings (phase-0 constants, nothing redefined)

Phase 1 uses the **recipient/deal** bindings, not the intents quorum ones:

| Datum | Definition (phase 0) |
|---|---|
| Watch binding | `recipientHash = blake2b256("ergo-intent/monero-recipient/v1" ‖ address_bytes ‖ dealNonce ‖ amount_piconero)` |
| Deal identity | `dealId = blake2b256(deal_terms_v2)` — includes `recipientHash` |
| Proof message | `"p2pgate/monero-payment/v1:" ‖ lowercase_hex(dealId)` (90 bytes) |
| On-chain payload | the bare 32-byte `dealId` in the oracle box's `R4` |

(The recipient-hash domain was renamed off the `p2pgate/` prefix and the
amount added to the preimage on 2026-10-24, owner decision — see phase-0 §4.2.
The proof-message prefix is unchanged.)

The chain sees only `dealId`. The full address lives in the verifier's watch
set and nowhere else. The intents `address_hash`/`eventId` encodings are
**not used in phase 1** — they enter with the quorum in phase 4.

`deal_terms_v2` reaches the verifier inside the watch registration (§5.2),
and the verifier recomputes both `recipientHash` and `dealId` from it plus
the supplied address; a mismatch is rejected at registration, before any
Monero work.

---

## 4. The `monero-verifier` module (`~/ergo/intents`)

New Gradle module, registered in `~/ergo/intents/settings.gradle.kts`:

```
oracle-monero/        (phase 0, unchanged)
monero-verifier/
  build.gradle.kts
  src/main/kotlin/p2pgate/monero/verifier/
    Config.kt  WatchStore.kt  MoneroRpc.kt  Pipeline.kt
    ReorgWatcher.kt  Poster.kt  Keystore.kt  Api.kt  Main.kt
  src/test/kotlin/p2pgate/monero/verifier/ ...
```

Dependencies: `:oracle-monero`, Ktor server (Netty) + client, ergo-appkit
6.0.1 (the poster's transaction building/signing — same version as p2pgate),
kotlinx-serialization-json, BouncyCastle (via `:oracle-monero`'s Keccak),
JUnit 5.

### 4.1 Configuration (environment, no secrets in files)

| Variable | Meaning | Default |
|---|---|---|
| `MONERO_NETWORK` | `mainnet` (owner decision: mainnet for testing) | required |
| `MONERO_DAEMON_URL` | `monerod` RPC | required |
| `MONERO_WALLET_RPC_URL` | `monero-wallet-rpc` with a throwaway wallet open (holds no funds; `check_tx_proof` is pure verification) | required |
| `ERGO_NODE_URL` | tx broadcast and height; also box lookup with `ERGO_CHAIN_SOURCE=node` | required |
| `ERGO_CHAIN_SOURCE` | `explorer` (phase-1 default) or `node` (node-only; no explorer dependency) | `explorer` |
| `ERGO_EXPLORER_URL` | box lookup when `ERGO_CHAIN_SOURCE=explorer` | required for `explorer`; optional for `node` |
| `ORACLE_KEYSTORE_FILE` / `ORACLE_KEYSTORE_PASS` | the oracle signing key | required |
| `ORACLE_BOX_ID`, `ORACLE_ERGO_TREE_HEX` | the deployed oracle box and its proposition bytes (§2.2) | required |
| `ORACLE_NFT_ID` | published NFT id | required |
| `CONFIRMATIONS_DEFAULT` | `N` | `10` |
| `WATCH_TOKEN` | bearer for `/internal/*` until mTLS (§9 Q3) | required |

Monero version is pinned (`v0.18.4.x`; phase 0 pinned the address format to
`v0.18.0.0-2841-g8340be5e9` — re-verify prefixes/proof RPC if the deployment
version moves).

### 4.2 Watch set

`WatchStore` — a JDBC-shaped interface with an in-memory implementation for
unit tests and PostgreSQL for deployment (the p2pgate `DealStore` pattern).
One active entry per `dealId`:

```
(dealId, dealTermsV2, address, addressBytes, recipientHash,
 amountPiconero, expiresAt, minConfirmations, status,
 txid, proof, inclusionHeight, attestationBoxId, rejectReason)
```

`status`: `WATCHING → PROOF_SUBMITTED → CONFIRMING → READY → POSTED |
REJECTED | REORGED | EXPIRED`. Every transition is idempotent; re-registering
the same `dealId` with identical fields returns the existing entry, with
different fields is `409`.

### 4.3 Verification pipeline

On `POST /v1/attestations {dealId, txid, proof}`, in this order (adapted from
`monero-oracle.md` §4.2 to the p2pgate bindings):

1. **Watch entry** exists, status `WATCHING`/`CONFIRMING`, `now < expiresAt`.
2. **Message** is recomputed as `dealProofMessage(dealId)`; the caller does
   not supply it.
3. **Proof.** `check_tx_proof(txid, address, message, proof)` via wallet RPC
   must return `Good` with `in_pool = false`.
4. **Transaction identity.** `get_transactions(txid)`: the daemon's hash
   equals `txid`; the inclusion height is read here, not from the caller.
5. **Amount.** The proof's received amount equals `amountPiconero` exactly.
   No partial payments, no multi-tx sums, exact `(address, amount)` in one
   transaction (parent §4.2 "do not").
6. **Confirmations.** `currentHeight - inclusionHeight >= minConfirmations`
   (per-entry, default 10; large deals 20 — a quote-layer decision, phase 2).
7. **Replay.** This `dealId` has never reached `POSTED`; this `txid` is not
   attached to a different `dealId`.

Rejection codes are stable and machine-readable: `unknown_deal`, `expired`,
`bad_proof`, `tx_not_found`, `height_mismatch`, `wrong_amount`,
`unconfirmed` (with `{confirmations, required}`), `replay`, `in_flight`.

### 4.4 Reorg handling

`ReorgWatcher` polls `get_info` and re-checks every entry in `CONFIRMING` /
`READY` / (recently) `POSTED`: if the block at `inclusionHeight` is no longer
the canonical block carrying `txid`, the entry becomes `REORGED`, any unposted
attestation is cancelled, and an already-posted attestation raises an alert
(the vault may already have released — that residual risk is documented in
the parent §8 and is why `N` exists; slashing is a governance question, not
code).

### 4.5 Attestation poster

Spends the oracle box and recreates it at `OUTPUTS(0)`: same proposition
bytes (config), same NFT (id and amount — the contract enforces this), `R4 =
dealId`. Signed by the oracle key from the keystore; broadcast through the
Ergo node. Box lookup is explorer-first by default and node-only with
`ERGO_CHAIN_SOURCE=node` (`/blockchain/box/unspent/...`), so a deployment can
run without `api.ergoplatform.com`.

The serialization rule (from `oracle.es`'s header comment, and p2pgate's
`OracleClient` discipline):

- **one attestation in flight** — a release using the current attestation
  must confirm on-chain before the next posting; a second request while one
  is unconfirmed gets `409 in_flight`;
- re-check the deal id and the current box id before signing;
- **never post a second attestation for the same `dealId`** — the poster
  checks the entry status and the chain before building;
- on broadcast failure or rejection, leave the entry `READY` and retryable;
  never leave the oracle box ambiguous.

### 4.6 API

```
POST /internal/watch        bearer-auth; body §5.2; → 200 {dealId} | 409 | 422
POST /v1/attestations       {dealId, txid, proof} →
                              200 {dealId, boxId}                      (posted)
                              202 {dealId, confirmations, required}    (pending)
                              409 {reason: "in_flight"} | 4xx codes §4.3
GET  /v1/attestations/{id}  → {dealId, status, boxId?} | 404
GET  /v1/health             → {moneroLag, walletRpcOk, lastAttestationAge,
                               pendingCount}
```

### 4.7 Redaction

The full address, the proof, and the txid never appear in logs or in any
`/v1/` response. Logs carry `dealId`, status, and counts. One test (§7.2)
captures the log output of a full happy-path run and asserts the address and
proof strings are absent.

---

## 5. Data formats

### 5.1 Keystore file

The p2pgate `KeyVault` format (AES-256-GCM, PBKDF2-HMAC-SHA512 210k rounds,
header as AAD, `rw-------` before first write) applied to a single 32-byte
secp256k1 secret. Re-implemented in `monero-verifier` (the TUI class is not a
library); ~100 lines, vector-tested against a fixed passphrase/salt.

### 5.2 Watch registration request

```json
{
  "dealTermsV2": "<280 hex chars>",
  "address": "<full Monero address>",
  "amountPiconero": "1000000000000",
  "expiresAt": 1893456000,
  "minConfirmations": 10
}
```

The verifier decodes the address (phase-0 `decodeAddress`: 69 bytes, checksum,
network matches `MONERO_NETWORK`, integrated rejected), parses
`dealTermsV2` (phase-0 `DealTermsV2.decode`), recomputes
`recipientHash(address, dealNonce, amount)` and `dealId`, and requires:
`recipientHash` equality, `amountPiconero == terms.amount`, `quoteExpiry`
consistent with `expiresAt`. Any mismatch → `422` with the field named.
u64 fields are decimal strings in JSON, never numbers.

### 5.3 Ergo attestation transaction

One input (the current oracle box), one output (`OUTPUTS(0)`: same
proposition bytes, same NFT, `R4 = dealId`, value >= the box's value minus
miner fee is **not** required — `oracle.es` does not conserve value; the
poster tops up to the nominal value from the operator's ERG input instead),
plus the fee input/change. Data inputs: none. The transaction is built and
signed by ergo-appkit with the oracle key.

---

## 6. Deployment and runbook

All of this runs on **Monero mainnet and Ergo mainnet** with small capped
amounts (an XMR fraction per deal, a few ERG of collateral); mainnet testing
is the owner decision, so the caps and the key ceremony are what carry the
risk budget.

1. Monero mainnet: run `monerod` and `monero-wallet-rpc` with a
   throwaway wallet. Ergo mainnet: explorer/node URL.
2. Key ceremony + NFT mint + oracle box creation (§2.2); record
   `ORACLE_BOX_ID`, `ORACLE_ERGO_TREE_HEX`, `ORACLE_NFT_ID`.
3. Fund the poster with a small ERG amount for fees/top-ups.
4. Start the verifier; check `/v1/health`.
5. Pilot deal, by hand:
   - register a watch entry for a mainnet subaddress;
   - send the (small) XMR payment from a wallet with `store-tx-info` on;
   - `get_tx_proof(txid, address, message)` → submit;
   - watch `202` → `200`;
   - fund a p2pgate mainnet vault with `R7 = ORACLE_NFT_ID` (the phase-2
     backend flow does not exist yet — use the contracts/e2e tooling);
   - build the release with the attestation box as `dataInputs(0)`, seller
     co-signs, collateral pays out.
6. Negative runs (parent §4.3): wrong address, wrong amount, wrong txid,
   unconfirmed, replayed `dealId`, second attestation attempt, foreign box
   with the same script but no NFT. A reorg cannot be induced on mainnet —
   that case is covered by the mocked-chain unit test (§7.1.9), and the
   10-confirmation policy is the live mitigation.

---

## 7. Test matrix

### 7.1 Unit (intents, mocked RPC)

The Monero daemon/wallet RPC are HTTP clients behind interfaces; tests drive
them with recorded fixtures and a mock HTTP server (the p2pgate Ktor-client
test pattern).

- 7.1.1. Valid proof → `READY`; all fields echoed correctly.
- 7.1.2. `check_tx_proof` returns non-`Good` → `bad_proof`.
- 7.1.3. Daemon has no such tx → `tx_not_found`.
- 7.1.4. Received amount ≠ `amountPiconero` → `wrong_amount`.
- 7.1.5. Below `N` → `202 unconfirmed` with `{confirmations, required}`.
- 7.1.6. Registration: `recipientHash` mismatch → `422`; integrated address
  → `422`; wrong network → `422`; amount mismatch vs deal terms → `422`.
- 7.1.7. Same `dealId` + same fields re-registered → idempotent `200`;
  different fields → `409`.
- 7.1.8. Same `txid` under a second `dealId` → `replay`.
- 7.1.9. Reorg: the canonical block at `inclusionHeight` changes → entry
  `REORGED`, no attestation.
- 7.1.10. Expired watch entry → `expired`.
- 7.1.11. Every u64 boundary: `2^63` amount parses and compares as unsigned.

### 7.2 Poster and keystore (mocked Ergo chain)

- 7.2.1. `OUTPUTS(0)` shape: proposition bytes, NFT id and amount preserved,
  `R4 == dealId`; prover-verified against the compiled `oracle.es` (the
  verifier test compiles the script via sigma, once, for verification only).
- 7.2.2. One in flight: second `POST` while unconfirmed → `409 in_flight`.
- 7.2.3. Never twice: a `POSTED` entry cannot produce a second attestation,
  even after the first confirms.
- 7.2.4. Broadcast failure leaves the entry `READY` and the box untouched.
- 7.2.5. Keystore round-trip vs a fixed vector; wrong passphrase rejected;
  file permissions are `rw-------`.
- 7.2.6. Redaction: captured logs of a full run contain neither the address
  nor the proof nor the txid.

### 7.3 Contracts (this repo)

The `MoneroOracleSpec.kt` set from §2.3 in the `contracts/` module against the
vendored `oracle.es`.

### 7.4 End-to-end (manual, §6 runbook)

- Happy path: mainnet XMR payment → attestation → mainnet vault release.
- Release without the attestation box fails; with a foreign box (same script,
  no NFT) fails; with the USDT oracle's box fails.
- The full Monero address appears in no Ergo register, context var, log line,
  or `/v1/` response.
- No view key is used or stored anywhere.

---

## 8. Task list

| Day | Task | Output |
|---|---|---|
| 1–2 | `contracts/` module: vendored `oracle.es`, test harness port, `MoneroOracleSpec` | green `:contracts:test` |
| 3–4 | `monero-verifier` skeleton: module, config, `WatchStore`, RPC clients, fixtures | mocked unit tests 7.1.1–7.1.5 |
| 5 | Pipeline completeness: registration validation, replay, expiry | 7.1.6–7.1.11 |
| 6 | `ReorgWatcher` | 7.1.9 |
| 7–8 | `Poster` + `Keystore` + serialization rule | 7.2.1–7.2.5 |
| 9 | API + redaction + health | 7.2.6, API tests |
| 10–11 | Deployment tooling + §6 runbook on mainnet | §7.4 evidence |

**Acceptance commands**

```
cd ~/ergo/intents && export JAVA_HOME=$HOME/.local/opt/jdk-17.0.20.1+1 \
  && ./gradlew :oracle-monero:test :monero-verifier:test :contracts:test \
  && python3 scripts/monero_vectors.py --check
```

Plus the manual §7.4 checklist; phase 1 is done only when the parent §12
sentence is true on both mainnets.

---

## 9. Open questions

1. **Watch authentication.** Bearer token for the standalone phase
   (recommended), mTLS when the p2pgate backend calls it in phase 2. The
   endpoint is operator-internal either way.
2. **PostgreSQL timing.** In-memory is enough for the pilot; Postgres before
   any real deployment (crash recovery of `POSTED` state is the reason).
3. **Keystore vs HSM.** File keystore for phase 1; HSM review is a phase-2
   mainnet gate (parent §5.4).
4. **Monero version pin.** Pin the daemon/wallet version in deployment;
   FCMP++ changes stay behind the phase-0 `version` byte when they land
   (`monero-oracle.md` §11 Q10).
5. **Who registers the watch.** Phase 1: by hand. Phase 2: the backend at
   funding time. The API is designed for both.
6. **Oracle box value policy.** The script does not conserve ERG; the poster
   tops up from the operator input. Fine at one-in-flight; revisit if the
   phase-3 config box removes the serialization.
7. **p2pgate spec updates.** `specs/oracle-integration.md` §3.1/§4.1 and
   `specs/vault-contract.md` §8.2 carry USDT-only or stale XMR notes; update
   them when phase 2 wires the backend, not in this phase.

---

## 10. Cross-references

- `monero-cash-to-xmr-plan.md` §4 — the phase-1 outline this expands; §8
  cross-cutting risks; §12 definition of done.
- `phase-0-monero-encoding.md` — every byte layout used here.
- `monero-oracle.md` §4 — the quorum-side verification procedure this
  mirrors with p2pgate bindings; §11 Q5/Q7 carry the confirmation-depth and
  replay-registry decisions forward to phase 4.
- `monero-view-keys-and-payment-proofs.md` §4, §7 — the proof model and the
  privacy checklist (no view keys, invoice-bound messages).
- p2pgate: `specs/oracle-integration.md` §3.1 (NFT trust root), §4
  (Kotlin oracle architecture this service parallels), §5 (liveness/auto-pause
  discipline); `contracts/src/main/ergoscript/oracle.es` (the contract);
  `apps/core/ergo/DevOracle.kt` (the dev attestation builder the poster
  mirrors).

# Plan — Centralized Monero Oracle → Cash-to-XMR → Intents

**Status:** implementation plan, 2026-10-22.
**Base:** `~/ergo/p2pgate` for phases 1–2; `~/ergo/intents` for phase 4.
**Companion specs:** `~/ergo/intents/monero-oracle.md`,
`~/ergo/intents/monero-view-keys-and-payment-proofs.md`,
`~/ergo/intents/ergo-intents-crosschain.md`,
`~/ergo/p2pgate/specs/oracle-integration.md`,
`~/ergo/p2pgate/specs/vault-contract.md`,
`~/ergo/p2pgate/specs/deal-protocol.md`.

---

## 1. Goal and sequencing

Ship a working cash→XMR on-ramp first, with one trusted oracle, then replace the
oracle with a federation, then move to intents.

| Phase | Product | Oracle | New on-chain work |
|---|---|---|---|
| 0 | none | none | none — pin encoding and vectors |
| 1 | standalone Monero attestation | 1-of-1, NFT-authenticated | recompile `oracle.es` with a Monero key/NFT |
| 2 | cash→XMR on p2pgate | 1-of-1 | none in the vault; XMR deal terms only |
| 3 | cash→XMR, hardened | k-of-n guard set | GuardSign/Lock fork; vault check swap |
| 4 | intents / MM settlement | permissionless quorum | commitment + aggregate + MM note change |

The vault contracts do **not** change in phases 1–3. `vault_funded.es` and
`vault_payment_proven.es` are asset-agnostic: they check the oracle NFT and
`R4 == dealId`, and pay out the collateral token. The XMR address never needs to
be understood by the vault.

**What is deliberately not in this plan**

- rsXMR. The vault collateral stays USE. XMR is only the asset the seller sends.
- A trustless Monero verifier in ErgoScript. No Keccak-256, no ring-signature
  verification; the oracle is the verification layer.
- View-key escrow or view-key scanning. Use `check_tx_proof`.
- A new vault contract. Reuse p2pgate's.
- A bridge. No XMR is wrapped or custodied.

---

## 2. Decisions (defaults to confirm)

| # | Decision | Default |
|---|---|---|
| D1 | Collateral asset | USE. rsXMR does not exist; ERG-only would need a vault change |
| D2 | Address binding | Add `recipientHash` to the XMR deal terms; `dealId` commits to it |
| D3 | Phase-1 on-chain payload | p2pgate `dealId` (32 B). The standalone `eventId` waits for phase 4 |
| D4 | Repo | Build everything in `~/ergo/intents` (changed 2026-10-24 from "inside `~/ergo/p2pgate`"); p2pgate is a read-only reference, its scripts are vendored into `intents/contracts/` |
| D5 | Verifier language | Kotlin/Ktor, matching the p2pgate backend; a Rust verifier is a later optimisation |
| D6 | Confirmation depth | 10 Monero blocks (~20 min); 20 for large deals, enforced by the oracle policy |
| D7 | Address hygiene | Fresh Monero subaddress per deal |
| D8 | Phase 3 | Do it if the pilot needs more than one trusted operator; otherwise go straight to phase 4 |

`recipientHash` uses the deal nonce as the salt, not the `dealId`, to avoid
circularity, and commits to the amount as well (owner decision, 2026-10-24 —
the domain was renamed off the `p2pgate/` prefix at the same time):

```
recipientHash = blake2b256(
    "ergo-intent/monero-recipient/v1"  // 31 ASCII bytes
    || address_bytes                   // 69-byte decoded Monero address
    || dealNonce                       // 16 bytes from the deal terms
    || amount_piconero                 // 8 bytes, big-endian u64
)
dealId = blake2b256(deal_terms_v2_serialization)   // includes recipientHash
```

The chain sees only `dealId`. The oracle's watch set holds the full address.

---

## 3. Phase 0 — pin the encoding (3–5 days)

**Detailed plan:** `phase-0-monero-encoding.md` (byte layouts, domains, test
matrix, acceptance commands).

**Deliverables**

- `monero-encoding` reference implementation (Kotlin first) with:
  - base58 decode + checksum + 69-byte length check;
  - network prefix validation (mainnet/stagenet/testnet);
  - integrated-address rejection (77 bytes);
  - `recipientHash` for p2pgate (`dealNonce` salt);
  - standalone `address_hash` and `eventId` for phase 4
    (`monero-oracle.md` §3);
  - proof message:
    `"ergo-intent/monero-payment/v1:" || lowercase_hex(invoice_id)`;
  - p2pgate proof message:
    `"p2pgate/monero-payment/v1:" || lowercase_hex(dealId)`.
- Reference module `~/ergo/intents/oracle-monero/` with tests and a CLI
  (**done 2026-10-24** — the module landed in the intents repo, not p2pgate);
  the independent Python cross-check and the JSON vectors live beside it.
  - standard mainnet address;
  - subaddress;
  - integrated address → rejected;
  - bad checksum → rejected;
  - same address with two different nonces → different `recipientHash`;
  - one-bit change in each event field → different `eventId`.
- Kotlin and Python produce identical bytes for every vector. Scala/Rust
  encoders are later ports, not phase-0 requirements.

**Acceptance**

- All vectors pass in CI.
- The event preimage is exactly 142 bytes and the field order is pinned in a
  table.
- The p2pgate v2 deal-terms serialization is written down and versioned:

```
version        1 byte   0x02
dealNonce      16 bytes
asset          1 byte   0x03 = XMR
srcChainId     1 byte   0x03 = Monero
amount         8 bytes  piconero (10^-12 XMR), big-endian
fiatAmount     8 bytes
fiatCurrency   3 bytes
buyerPubKey    33 bytes
sellerPubKey   33 bytes
quoteExpiry    4 bytes
recipientHash  32 bytes
```

USDT deals stay on deal-terms v1. The vault only stores `dealId`, so no vault
change is needed; the apps/backend branch on the version.

**Do not**

- Put the Monero address itself in the deal terms.
- Put the confirmation count in the event (it is time-dependent; attestors at
  different heights would produce different event ids).
- Reuse `recipientHash` with a different domain separator for another purpose.

---

## 4. Phase 1 — centralized Monero oracle (1–2 weeks)

**Detailed plan:** `phase-1-monero-oracle.md` (component layout, verifier
pipeline, key ceremony, test matrix, acceptance commands). **Code landed
2026-10-25** — `:contracts` (vendored scripts + Monero oracle spec) and
`:monero-verifier` in this repo; the manual mainnet runbook, PostgreSQL store,
and key-ceremony tooling remain open.

**Goal:** a Monero payment can produce an Ergo attestation box that the existing
p2pgate vault accepts, with no new vault code.

### 4.1 On-chain

- Reuse `~/ergo/p2pgate/contracts/src/main/ergoscript/oracle.es` unchanged.
- Add compiler params:
  - `MONERO_ORACLE_NFT_ID` — a freshly minted singleton NFT;
  - `MONERO_ORACLE_KEY` — 33-byte compressed secp256k1 point, held in an HSM or
    encrypted keystore.
- Deploy one Monero oracle box:
  - `tokens(0) = MONERO_ORACLE_NFT_ID`;
  - `proveDlog(MONERO_ORACLE_KEY)` guards spends;
  - R4 is written per attestation (`dealId`).
- Publish the NFT id. XMR vaults pin it in R7.
- Keep the USDT oracle separate: its own NFT/key, its own box. A vault's R7
  selects the oracle, so USDT and XMR vaults cannot be mixed by accident.

**Acceptance**

- `OracleContractSpec`-style tests pass with the Monero params: NFT preserved
  into `OUTPUTS(0)`, wrong key fails, R4 can be any 32 bytes.
- A vault funded with `R7 = MONERO_ORACLE_NFT_ID` releases only when the data
  input carries that NFT and `R4 == vault.R4`.

### 4.2 Off-chain verifier

New module, recommended `~/ergo/p2pgate/backend/src/main/kotlin/.../monero/` or a
separate `~/ergo/p2pgate/oracle-monero/` Gradle module (D4/D5).

Components:

- **Watch-set registry.** `POST /internal/watch` (mTLS, not exposed):
  ```json
  {"dealId":"<32B hex>","address":"<full Monero address>",
   "amountPiconero":123,"expiresAt":<unix>}
  ```
  Store `(dealId, address, addressBytes, recipientHash, amount, expiresAt,
  status)`. One active entry per deal.
- **Address decoder.** Reuse the phase-0 encoder. Reject integrated addresses,
  wrong network, bad checksum.
- **Monero reader.**
  - `monerod`: `get_transactions`, `get_info`,
    `get_block_header_by_height`.
  - `monero-wallet-rpc`: `check_tx_proof(txid, address, message, proof)`.
  - The verifier must confirm: proof `Good`, tx hash == `txid`, inclusion
    height == claimed height, received amount == `amountPiconero`, current
    height − inclusion height ≥ N.
- **Event DB.** PostgreSQL; idempotent; stores
  `(dealId, txid, addressHash, amount, height, confirmations, status,
  rejectReason)`. Roll back candidates whose block leaves the canonical chain.
- **Attestation poster.** Spend the Monero oracle box, recreate it at
  `OUTPUTS(0)` with the NFT and R4 = `dealId`. One attestation in flight:
  - wait for the previous release tx to confirm before the next posting;
  - re-check by deal id / box id before posting;
  - never post a second attestation for the same `dealId`.
- **API.**
  - `POST /v1/attestations {dealId}` → `{boxId, payload}` when ready, or `202`
    with `{txid, height, confirmations, required}` while pending, or `409`
    while a previous attestation is in flight.
  - `GET /v1/health` → Monero daemon lag, wallet RPC health, last attestation
    age, pending count.
- **Redaction.** The full address and proof never appear in logs or the public
  API. The API returns the `dealId` and box id only.

**Do not**

- Call `check_tx_key` or ask for the view key. `check_tx_proof` is the
  verification primitive.
- Copy the USDT taint screen. Monero has no equivalent; AML is the
  seller/operator's off-chain check. Do not claim the attestation is
  "screened".
- Let the verifier post an attestation for a partial payment, a multi-tx sum,
  or a wrong address. Exact `(address, amount)` in one transaction.

### 4.3 End-to-end

- Monero mainnet: buyer subaddress, seller sends XMR (small capped amount),
  seller (or a relayer)
  generates `get_tx_proof`, posts it to the verifier, verifier waits 10 blocks,
  posts the attestation.
- Ergo mainnet: a p2pgate vault with `R7 = MONERO_ORACLE_NFT_ID`; the seller
  builds the release tx with the attestation box as `CONTEXT.dataInputs(0)`,
  signs, and receives the USE collateral.
- Negative tests: wrong address, wrong amount, wrong txid, wrong message,
  unconfirmed, replayed `dealId`, second attestation for the same deal, foreign
  box with the same script but no NFT.

**Acceptance**

- Release without the attestation fails.
- Release with the attestation succeeds.
- The full Monero address appears in no Ergo register, context var or script.
- No view key is used or stored.
- A reorged tx is not attested; a second attestation for the same deal is
  refused.

---

## 5. Phase 2 — cash→XMR on the p2pgate vault (2–4 weeks)

**Goal:** a buyer hands cash to a seller, the seller sends XMR to the buyer's
fresh subaddress, the oracle attests the payment, and the seller's USE
collateral is released. If the seller takes the cash and does not send XMR, the
buyer claims the collateral on the seller-signed handoff record.

### 5.1 Contract work

**None in the vault.** Reuse:

- `vault_funded.es` — paths A (reclaim), B (claim on handoff record), C (release
  on oracle data input + seller co-signature);
- `vault_payment_proven.es` — path D (claim payout) and C′ (contest with the
  oracle attestation);
- `oracle.es` — phase 1 Monero oracle.

Deployment parameters per XMR vault:

- `R7 = MONERO_ORACLE_NFT_ID`;
- collateral = USE, amount = insured XMR value at the quoted USE/XMR rate;
- `timeoutHeight` = funding height + 720 (~24h);
- `CLAIM_MATURATION` remains the hardcoded 360 blocks (~12h).

### 5.2 Deal protocol

- Add `asset=0x03` (XMR) and `srcChainId=0x03` (Monero) to the reserved codes.
- Add `recipientHash` (32 B) to the v2 XMR terms; `dealId` commits to it.
- Keep the full Monero address off-chain:
  - the buyer's app generates a fresh subaddress per deal;
  - the backend registers it with the oracle watch set at funding;
  - the oracle stores it; Ergo stores only `dealId`.
- Quote: pin the USE/XMR rate, the XMR amount in piconero, the fiat amount, and
  the USE collateral amount. The vault only sees the USE token amount; the deal
  terms carry the XMR amount.
- The existing handoff record (52-byte `P2PH`) is unchanged. The seller signs it
  after counting the cash. It is the buyer's claim artifact if the XMR never
  arrives.

### 5.3 UX and backend

- Buyer app: enter/scan a Monero address, or generate a fresh subaddress; show
  the XMR amount, the USE collateral, the oracle confirmation status
  (`PAYMENT_PENDING → PAYMENT_CONFIRMED → RELEASED`).
- Seller app/dashboard: show the XMR address and amount, the 10-confirmation
  policy, and the attestation status; block the release action until the
  attestation box is available.
- Proof generation: the seller's Monero wallet must retain the tx key. Monero
  wallets store tx keys when `store-tx-info` is enabled; verify this in the
  seller onboarding. The proof generation must be a button, not a manual CLI.
- Claim/contest UX is unchanged: the buyer opens a claim with the
  seller-signed handoff record; the seller contests with the oracle
  attestation during the 12h maturation.
- Operator backend: reuse the p2pgate state machine, vault lane, quote feed,
  and release builder. Add a Monero observer health card; pause quotes if the
  observer is lagging.

### 5.4 Validation

- Monero + Ergo mainnet end-to-end (owner decision: mainnet for testing, with
  small capped amounts):
  - happy path: cash handoff → XMR → 10 confirmations → attestation → release;
  - seller takes cash, no XMR → claim → 12h → buyer payout;
  - seller sends XMR, buyer opens a false claim → seller contests with the
    attestation → claim killed;
  - wrong amount / partial payment → no attestation → claim path;
  - reorg before 10 confirmations → no attestation (mocked-chain unit tests;
    a mainnet reorg cannot be induced on demand);
  - timeout with no claim → seller reclaim.
- Raising the deal caps only after:
  - the oracle's key management is reviewed;
  - the operator backend's auto-release is tested against the serialization
    rule;
  - the legal/AML review of the cash leg is done.

**Acceptance**

- A full cash→XMR deal on mainnet (small capped amount) with no changes to the
  vault contracts.
- No rsXMR, no Monero light client, no Keccak, no view-key disclosure.
- The buyer's Monero address is absent from Ergo.
- The seller's collateral is released only with the oracle attestation and the
  seller's co-signature; the oracle alone cannot move funds.

---

## 6. Phase 3 — k-of-n guard set (optional intermediate, 2–3 weeks)

**Why:** phase 1 is one key; phase 3 removes the single point of failure without
the full intents machinery. It also removes the one-attestation-in-flight
bottleneck, because the guard set box is a config box, not a per-event
attestation box.

**Design (p2pgate `oracle-integration.md` §3.2, Rosen-derived)**

- Fork `GuardSign.es` / `Lock.es`:
  - guard-set box with a GuardNFT;
  - `R4 = Coll[Coll[Byte]]` guard public keys;
  - `R5 = [paymentThreshold, updateThreshold]`;
  - rotation spends the box with the update threshold and writes new R4/R5.
- Vault change: replace the single check
  "data input carries the oracle NFT and `R4 == dealId`" with
  "data input is the guard-set box (NFT), and `atLeast(k, guardPks)` sign the
  32-byte `dealId` (or `blake2b256(dealId)`)".
- Guard signatures ride in the release transaction as context vars; the guard
  set box is a data input with the current key set.
- The payload, vault registers, deal protocol, apps and wire formats do not
  change. The USDT leg can adopt the same upgrade later.

**Acceptance**

- k-of-n release works; k−1 fails.
- One compromised guard cannot release.
- Rotation changes the key set without stranding live vaults.
- The release path still requires the seller's co-signature.

**When to skip:** if the pilot is a single operator and the deal caps are small,
phase 2 is enough; go straight to phase 4 when the product needs permissionless
attestation.

---

## 7. Phase 4 — intents (later)

**Goal:** replace the trusted oracle with a permissionless attestation quorum and
settle MM notes against Monero events. This is the `monero-oracle.md` design,
not the p2pgate vault.

### 7.1 Shared pieces

- The Monero verifier and encoding from phases 0–1.
- The event schema: `eventId`, `address_hash`, proof message, confirmation
  policy, replay registry.

### 7.2 Contracts

- `AttestationCommitment.es`:
  - R4 = `eventId`, R5 = `blake2b256(address_hash || nftId)`,
    R6 = Monero height, R7 = attestor owner;
  - `aggregate` path creates the aggregate and returns the NFT/stake to the
    attestor's permit;
  - `redeem` path after expiry.
- `Attestation.es`:
  - R4 = participant digest, R5 = `eventId`, R6 = `address_hash`,
    R7 = count;
  - replicate-only.
- MM contract: keep the existing fill path, but bind the attestation box:
  - the note gains an `attestationBoxId` (or a new register);
  - the fill checks `dataInput.id == note.attestationBoxId`, in addition to
    `R5 == note.eventId` and `R7 >= minAttestations`.

### 7.3 Provenance — the gap to close first

The current `monero-oracle.md` / cross-chain design checks only
`propositionBytes == ATTEST_SCRIPT_HASH`, `R5` and `R7`. That is **not enough**:
anyone can create a box with the aggregate script and arbitrary registers,
because a box's script only runs when the box is spent, not when it is created.
The p2pgate oracle avoids this with a singleton NFT; the aggregate needs an
equivalent anchor. Options:

1. **Box-id binding (recommended for v1).** The MM note commits to the exact
   aggregate box id; the MM verifies the aggregation transaction off-chain
   before signing (commitments, NFT approvals, aggregate registers). The fill
   checks the box id. Keeps the aggregate permissionless; no mutable pool state.
2. **Singleton pool NFT.** The aggregate holds a pool NFT; one event at a time.
   Reuses the p2pgate model; simplest but serialized.
3. **Aggregate as a spent input.** The aggregate is consumed by the fill, with
   a quorum proof in its script. No data-input forgery, but one-time use and
   more complex.

Pick one before writing the MM contract. Option 1 is the best fit for intents;
option 2 is the quickest bridge from phase 2/3.

### 7.4 Replay and double-claim

- Off-chain `(txid → eventId)` registry, checked by every attestor and by the
  MM before signing.
- v2: on-chain AVL nullifier in a singleton state box.
- Remember: one Monero tx can produce proofs for multiple invoice messages.
  The address hash is salted per invoice, so the two events look unrelated; the
  txid registry is the only thing preventing a double fill.

### 7.5 Acceptance

- k-of-n aggregate fills an MM note; k−1 fails.
- A fake aggregate with the right registers but no provenance is rejected by the
  box-id binding (or NFT/state check).
- A replayed txid under a second invoice is rejected.
- A reorged event is not filled.
- The MM contract still verifies the note's Schnorr signature and the recipient
  binding.

---

## 8. Cross-cutting risks

| Risk | Phase | Mitigation |
|---|---|---|
| Oracle key compromise releases collateral | 1–2 | HSM/keystore, oracle operator ≠ marketplace operator, deal caps, public audit log, phase 3 guard set |
| One attestation in flight serializes releases | 1–2 | Pilot only; phase 3 config box removes it; or batch/AVL state box |
| Monero reorg flips an attested payment | 1–2 | 10 confirmations (20 for large deals), reorg rollback in the event DB, no attestation before N |
| No Monero taint screen | 1–2 | Do not claim one; AML is the seller/operator's off-chain check; deal caps |
| `check_tx_proof` depends on wallet RPC | 1 | Pin the Monero version; health checks; a native verifier later |
| FCMP++ changes the proof format | 1–4 | Version the event (`version` byte) and the verifier; do not assume the current format is final |
| Wallet loses tx keys | 2 | Require `store-tx-info`; generate the proof in-app; test recovery |
| Full address leaks in logs | 1–2 | Redact; the API returns only `dealId`/box id; permissioned bundle storage |
| Deal-terms v2 breaks USDT | 2 | Version the serialization; USDT stays v1; the vault only sees `dealId` |
| Oracle auto-release is abused | 2 | The seller co-signs; the oracle cannot move funds alone; the buyer's claim path is independent |

---

## 9. Test matrix

### 9.1 Encoding (phase 0)

- Standard mainnet address → `recipientHash` for a fixed `dealNonce`.
- Subaddress → `recipientHash`; different nonce → different hash.
- Integrated address → rejected (77 bytes).
- Bad checksum → rejected.
- Event → `eventId`; one-bit change in each field → different id.
- Scala/Kotlin/Rust encoders agree on every vector.

### 9.2 Verifier (phase 1)

- Valid `InProof` and `OutProof` → accepted.
- Wrong address, txid, message, amount → rejected.
- Below N confirmations → rejected.
- Transaction height mismatch → rejected.
- Replayed `(txid, dealId)` → idempotent; second attestation refused.
- Same txid, different dealId → rejected by the registry.
- Reorged tx → rejected / rolled back.
- Unknown proof version → rejected.

### 9.3 Vault (phase 2)

- Release with the oracle data input + seller signature → succeeds.
- Release without the oracle, or with a foreign box without the NFT → fails.
- Release with the wrong `dealId` in R4 → fails.
- Claim on the seller-signed handoff record → `PAYMENT_PROVEN`.
- Claim payout after 12h → buyer.
- Contest with the attestation during maturation → claim killed.
- Reclaim after 24h with no claim → seller.
- Partial/misdirected XMR → no attestation → claim path.

### 9.4 Guard set (phase 3)

- k-of-n release; k−1 fails.
- One guard key compromised → no release.
- Rotation preserves live vaults.
- The seller's co-signature is still required.

### 9.5 Intents (phase 4)

- k genuine commitments → aggregate; k−1 fails.
- Duplicate NFT, wrong eventId, wrong address hash, wrong count → fail.
- Fake aggregate without provenance → rejected by box-id binding/NFT/state.
- MM fill with the bound aggregate → succeeds.
- Replayed txid under a second invoice → rejected.
- Reorged event → not filled.

---

## 10. File map

**Reuse unchanged**

- `~/ergo/p2pgate/contracts/src/main/ergoscript/oracle.es`
- `~/ergo/p2pgate/contracts/src/main/ergoscript/vault_funded.es`
- `~/ergo/p2pgate/contracts/src/main/ergoscript/vault_payment_proven.es`

**Modify**

- `~/ergo/p2pgate/contracts/src/main/kotlin/p2pgate/contracts/ContractParams.kt`
  — add Monero oracle NFT/key params.
- `~/ergo/p2pgate/specs/deal-protocol.md` §3.1 — v2 XMR terms, `recipientHash`,
  asset/chain codes.
- `~/ergo/p2pgate/specs/oracle-integration.md` §3.1/§4.1 — Monero observer,
  `check_tx_proof`, 10 confirmations, no taint screen.
- `~/ergo/p2pgate/specs/vault-contract.md` §8.2 — replace the stale
  `check_tx_key`/rsXMR note with the `check_tx_proof` + USE-collateral design.
- `~/ergo/p2pgate/onramp-insurance.md` §3.3 — same correction; keep the
  oracle-verified trust model.
- `~/ergo/p2pgate/specs/README.md` — mark the XMR leg as phase 2, not a
  placeholder.

**New** (all in `~/ergo/intents` — owner decision 2026-10-24: build everything
in the intents repo)

- `~/ergo/intents/monero-verifier/` — verifier, event DB, attestation API,
  attestation poster (`phase-1-monero-oracle.md`).
- `~/ergo/intents/contracts/` — vendored `oracle.es` with the Monero-parameter
  contract test suite (the vault scripts were vendored initially and removed
  2026-10-25: not needed here).
- `~/ergo/intents/monero-verifier/.../Deploy.kt` — phase-1 deployment tooling
  (key ceremony, NFT mint, oracle box creation); plan in
  `phase-1-deployment.md`.
- `~/ergo/p2pgate/specs/monero-oracle-integration.md` — deferred: only if
  phase 2 wires the p2pgate backend and `oracle-integration.md` becomes too
  USDT-specific.
- Phase 4: `~/ergo/intents/monero-oracle.md` contracts and tests.

---

## 11. Open questions

1. **D1 collateral** — USE is the only practical choice today. Confirm the
   quote/insurance model in USE, not XMR.
2. **D2 address binding** — `recipientHash` in the XMR deal terms, or only in
   the oracle watch set? Recommendation: in the terms, so the `dealId` commits
   to it.
3. **D5 verifier language** — Kotlin for speed and p2pgate integration, or Rust
   for a standalone service? Recommendation: Kotlin first.
4. **D6 confirmations** — 10 vs 20. Recommendation: 10 default, 20 for large
   deals, enforced by the oracle policy and the quote.
5. **Phase 3** — is a federation required for the pilot, or can it stay 1-of-1
   with caps? If the latter, phase 4 can follow directly.
6. **Phase 4 provenance** — box-id binding vs singleton pool NFT vs spent
   aggregate. Recommendation: box-id binding for intents; singleton NFT for a
   quick bridge.
7. **Oracle fee model** — phase 1 is infrastructure cost; no on-chain fee.
   Decide before phase 3/4 whether attestors are paid per event or by
   subscription.
8. **Monero wallet compatibility** — which wallets reliably store tx keys and
   support `get_tx_proof`? Test the buyer/seller onboarding on the chosen
   wallet before promising the UX.

---

## 12. Definition of done

**Phase 1:** a Monero mainnet payment produces an Ergo mainnet attestation box
that a p2pgate vault releases against, with no view key and no full address on
chain.

**Phase 2:** a buyer and seller complete a cash→XMR deal on both mainnets
(small capped amounts):
happy path, no-payment claim, and false-claim contest all pass; the vault
contracts are unchanged.

**Phase 3:** a k-of-n guard set releases the same vault; one key cannot.

**Phase 4:** an MM note fills against a permissionless Monero attestation
quorum, with the aggregate provenance bound and the replay registry enforced.

---

## 13. References

- `~/ergo/p2pgate/contracts/src/main/ergoscript/oracle.es` — the centralized
  NFT-authenticated oracle box.
- `~/ergo/p2pgate/contracts/src/main/ergoscript/vault_funded.es` — paths A/B/C,
  the oracle data-input check, the seller co-signature.
- `~/ergo/p2pgate/contracts/src/main/ergoscript/vault_payment_proven.es` —
  paths C′/D.
- `~/ergo/p2pgate/specs/oracle-integration.md` — phase 1 oracle, phase 2 guard
  set, watch set, confirmation/taint policy.
- `~/ergo/p2pgate/specs/vault-contract.md` — canonical constants and paths;
  §8.2 is the stale XMR note to replace.
- `~/ergo/p2pgate/specs/deal-protocol.md` — deal terms, handoff record,
  `dealId`.
- `~/ergo/intents/monero-oracle.md` — event schema, commitment/aggregate,
  phases 0–4 for the quorum version.
- `~/ergo/intents/monero-view-keys-and-payment-proofs.md` — proof model,
  `InProof`/`OutProof`, FCMP++ caveats, the no-view-key rule.
- `~/ergo/intents/ergo-intents-crosschain.md` — MM note and fill path, the
  aggregate shape, the trust model.

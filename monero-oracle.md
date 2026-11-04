# Monero Event Oracle Pool — Specification

*Companion to `ergo-intents-crosschain.md` (§3.3, §3.4, §5.2) and
[`monero-view-keys-and-payment-proofs.md`](monero-view-keys-and-payment-proofs.md). The cross-chain spec
defines the aggregate attestation box and the MM fill path; this document defines the first concrete event
type — a Monero payment to an address supplied off-chain — and the off-chain verifier that feeds it.*

**Status:** specification draft, 2026-10-22. No ErgoScript written or compiled for the contracts below.
The Monero proof model is the one established in `monero-view-keys-and-payment-proofs.md`; FCMP++ changes
are versioned, not assumed. §11 lists the decisions still open.

**Design rule:** the only Monero-specific datum written on-chain is a 32-byte `address_hash`. The full
address, txid, amount and payment proof stay off-chain, committed inside `eventId`. This is the literal
reading of "address hash on chain only".

---

## 1. Purpose and non-goals

The pool attests one thing: **a Monero transaction paid a given amount to a given address, with enough
confirmations, for a given invoice**. The attestation is a data box on Ergo that an MM collateral
contract can read as a data input (§3.4 of the cross-chain spec).

**In scope**

- A canonical Monero-payment event encoding (§3).
- An off-chain verification procedure based on Monero transaction proofs (§4).
- The attestor permit, commitment and aggregate contracts (§5).
- The attestor API and the MM-side verifier (§6).
- A phased implementation and test matrix (§9, §10).

**Out of scope**

- A bridge or a custodian. The pool never moves XMR and never holds spending authority.
- A price oracle. This is not EIP-0023's averaging pool; see `ergo-intents-crosschain.md` §3.1.
- View-key escrow or view-key scanning. The pool verifies **transaction proofs**, not view keys.
- SAL/membership proofs. They prove the sender's input, not a payment to the recipient
  (`monero-view-keys-and-payment-proofs.md` §6).
- The MM contract itself. §5.2 of the cross-chain spec is unchanged.
- On-chain tokenomics in v1. Attestation fees are an off-chain arrangement until §11 Q8 is resolved.

---

## 2. What the pool relies on

From `monero-view-keys-and-payment-proofs.md`:

- A Monero address is `(A, B)`, encoded with a network byte and checksum. `A` is the public view key,
  `B` the public spend key. A payment is not made "to `A`"; it is made to the address.
- A transaction proof (`get_tx_proof` / `check_tx_proof`) proves that a specific transaction paid a
  specific address, bound to a message. The verifier needs the **full address**, **txid**, **message** and
  **proof**; it does not need the private view key.
- `InProof` is produced by the recipient with the private view key; `OutProof` by the sender with the
  transaction secret. `check_tx_proof` accepts either.
- The proof returns the amount received by the address and the confirmation count.
- FCMP++ keeps the ECDH output derivation and incoming view keys. It does not define a new payment-proof
  protocol, and no production FCMP++ proof implementation exists yet. A versioned verifier is required.
- A SAL proof or membership proof is **not** a payment proof.

The pool therefore never asks for a view key. A user who wants ongoing auditing can make a separate
arrangement; that is not a per-payment proof and is not part of this spec.

---

## 3. Event encoding

### 3.1 Address hash

Decode the address from base58 and validate the checksum. `address_bytes` is the 69-byte binary form
`network_prefix(1) ‖ A(32) ‖ B(32) ‖ checksum(4)`; the prefix is a Monero varint, one byte for all
supported networks. Standard and subaddress forms are both 69 bytes; integrated addresses are 77 bytes
and are **rejected in v1** (deprecated).

```
address_hash = blake2b256(
    "ergo-intent/monero-address/v1"   // 29 ASCII bytes
    ‖ address_bytes                   // 69 bytes
    ‖ invoice_id                      // 32 bytes
)
```

Salted by `invoice_id` so the same Monero address is not linkable across intents. v1 always includes the
salt; do not omit `invoice_id` under the same domain. An unsalted pool mode, if ever needed, requires a
distinct domain and a new format version.

The MM must receive the full address off-chain and recompute this hash before signing; otherwise it is
trusting the attestors for the address binding. The hash is cheap to check.

### 3.2 Invoice and proof message

`invoice_id` is 32 random bytes chosen when the trade is agreed. It is also the proof message:

```
message = "ergo-intent/monero-payment/v1:" ‖ lowercase_hex(invoice_id)
```

The ASCII prefix is 30 bytes, the hex is 64, so the message is 94 bytes. Monero's proof binds
`prefix_hash = H(txid ‖ message)`, so a proof cannot be replayed against another invoice.

### 3.3 Canonical event

The full event is an off-chain byte string. `eventId` is its hash:

```
event_bytes =
    "ergo-intent/monero-event/v1"     // 27 ASCII bytes
    ‖ u8   version                    // 1
    ‖ u8   event_type                 // 1 = monero_payment
    ‖ u8   network                    // 0 mainnet, 1 stagenet, 2 testnet
    ‖ 32B  address_hash               // §3.1
    ‖ 32B  invoice_id
    ‖ 32B  txid
    ‖ u64  amount_piconero            // big-endian; 1 XMR = 10^12 piconero
    ‖ u64  block_height               // big-endian; the tx's inclusion height

eventId = blake2b256(event_bytes)
```

The event is 142 bytes. The `version` byte selects the proof/encoding version: `1` = current ECDH
transaction proof; a future FCMP++ version is `2`. `event_type` leaves room for other chains without
changing the pool contracts.

`block_height` is fixed once the transaction is included, so all attestors can produce the same event.
**Do not put the confirmation count in the event.** Confirmations are time-dependent; two attestors
checking at different heights would produce different `eventId`s and could never aggregate. The
confirmation policy is enforced before committing (§4.3) and is not part of the event.

### 3.4 On-chain footprint

The aggregate box carries only:

| Register | Type | Content |
|---|---|---|
| R4 | `Coll[Byte]` | participant digest — `blake2b256` of concatenated attestor NFT ids, input order |
| R5 | `Coll[Byte]` | `eventId` (32 B) |
| R6 | `Coll[Byte]` | `address_hash` (32 B) |
| R7 | `Int` | participant count |
| R8, R9 | — | free |

`R6` is the only human-meaningful Monero datum on-chain. The txid, amount, block height and invoice are
committed inside `R5` and live in the off-chain bundle. This is the thin-payload default.

This refines `ergo-intents-crosschain.md` §3.3, which types the payload register as `Coll[Coll[Byte]]`
because its reference shape was Rosen's twelve-field event. The Monero payload is a flat 32 bytes, so `R6`
is `Coll[Byte]`. The MM contract never parses the register, so the change is confined to the pool's
contracts and the encoder.

**Fat-payload alternative.** If indexers must see txid/amount/height on-chain, set `R6` to the full
`event_bytes` instead of `address_hash`. The contracts are agnostic: the commitment binds `R6` to the
attestor, and the MM still checks only `R5`. The trade is transparency versus data minimisation; thin is
the default because the requirement is "address hash only".

### 3.5 Canonical encoding rules

- All integers are unsigned big-endian, fixed width.
- Domain strings are ASCII, no NUL terminator, no length prefix. The version is inside the hashed bytes.
- `blake2b256` is Ergo's `blake2b256`, the same function used in `ergo-intents-crosschain.md` §5.2.
- The reference encoder and the test vectors in §10.1 are normative. If two implementations disagree on
  one byte, every `eventId` differs and every fill fails silently.

---

## 4. Attestor verification procedure

### 4.1 Inputs

The user (or a relayer) submits a bundle:

```json
{
  "address": "<full Monero address>",
  "address_hash": "<64 hex chars>",
  "invoice_id": "<64 hex chars>",
  "txid": "<64 hex chars>",
  "message": "ergo-intent/monero-payment/v1:<invoice hex>",
  "proof": "<Monero transaction proof>",
  "amount_piconero": 123456789012,
  "block_height": 1234567
}
```

The full address is never posted to Ergo. It is shared with each attestor and with the MM.

### 4.2 Checks, in order

1. **Address.** Base58 decode, checksum, 69-byte length, network prefix matches `network`. Reject
   integrated addresses.
2. **Address binding.** Recompute `address_hash` (§3.1) and compare with the value the pool will publish.
3. **Message binding.** Recompute the canonical message from `invoice_id`; reject a supplied message that
   differs.
4. **Proof.** Call `check_tx_proof(txid, address, message, proof)`. It must return `Good`.
5. **Transaction identity.** The fetched transaction's hash must equal `txid`; its inclusion height must
   equal `block_height`.
6. **Amount.** The proof's received amount must equal `amount_piconero`. If the bundle is for "at least"
   semantics, the pool must define it explicitly; v1 uses exact equality.
7. **Confirmations.** `current_monero_height - block_height >= N` (§4.3).
8. **Replay.** `(txid, invoice_id)` must not already be registered for a different event (§4.4).

Only then does the attestor create a commitment (§5.3).

### 4.3 Confirmation policy

- `N = 10` by default, matching the common exchange practice and the 10-block tree lag discussed for
  FCMP++.
- Larger trades may require `N = 20`; the threshold is a pool parameter, checked off-chain. The Ergo
  contract cannot see Monero heights, so this is not enforceable on-chain.
- A reorg after attestation is the residual risk. The event's `block_height` is committed in `eventId`,
  so a reorg that moves the transaction produces a different event; the old attestation is stale rather
  than silently reused. The pool should monitor reorgs and publish alerts. Slashing for a reorg is a
  governance decision, not an automatic on-chain rule.

### 4.4 Replay and double-claim

One Monero transaction can be used to generate proofs with **different messages**, i.e. for different
invoices, because the recipient holds the view key and can sign any message. The address hash is salted
per invoice, so the two events look unrelated on-chain. If each event reaches quorum, the same XMR payment
backs two Ergo fills.

This is the Monero version of test 4.3 in `ergo-intents-crosschain.md` §12, and it must be handled
explicitly:

- **v1:** a pool-wide `txid` registry. The coordinator publishes a signed `(txid → eventId)` record; each
  attestor checks it before committing and refuses a second event for the same txid. The registry can be
  an off-chain service or a small Ergo data box. It is a policy, not a consensus rule.
- **v2:** an on-chain nullifier. A singleton state box holds an AVL tree of seen txids, updated on each
  aggregate. This makes double-attestation a consensus failure rather than a policy failure, at the cost
  of a mutable pool state box — the thing `ergo-intents.md` §2 avoids for the MM, but acceptable for the
  pool if it is kept separate.
- **Backstop:** the MM checks the txid against the public registry before signing. It is the party that
  loses if the same payment is claimed twice.

The `eventId` alone cannot prevent this: the two events have different `eventId`s by construction.

---

## 5. Contracts

Three new contracts, plus the existing MM contract (unchanged).

```
attestor permit ──commit──> commitment ──aggregate──> aggregate (data box)
     ^                          │                         │
     └────────redeem────────────┘                         │
                                                          ▼
                                              MM fill: R5 == note.eventId
                                                       R7 >= minAttestations
```

### 5.1 `PoolConfig.es`

A singleton config box, modelled on `RepoConfig.es`:

| Field | Content |
|---|---|
| `tokens(0)` | pool config NFT (singleton) |
| R4 | `Coll[Coll[Byte]]` — approved attestor NFT ids |
| R5 | `Coll[Long]` — `[minAttestations, minStake, commitmentExpiry, unbonding]` |
| R6 | `Coll[Coll[Byte]]` — guard public keys, or a guard-box NFT id |

Paths: `update` — the guard threshold signs and creates a successor with the same NFT and new R4/R5.
v1 initialises the box with a fixed list at deployment; the box is what makes rotation possible later
without a new pool script.

### 5.2 `AttestorPermit.es`

| Field | Content |
|---|---|
| `tokens(0)` | attestor NFT, amount 1 |
| `tokens(1)` | stake token, amount `>= minStake` |
| R4 | attestor public key (33 B) or owner script hash |
| R5 | pool config NFT id (binds the permit to this pool) |

Paths:

- `commit(eventId, addressHash, height)` — owner signs; creates the commitment (§5.3) with the NFT and
  stake. The permit checks the commitment output's script hash, R4/R5/R6, `R7 == SELF.R4` (the permit
  owner), and that the config box is a data input with the pool's config NFT in `tokens(0)`, this
  attestor's NFT in R4, and a sufficient `minStake` in R5[1].
- `withdraw` — owner signs after `creationHeight + unbonding`; returns the stake to the owner and the NFT
  to a pool-controlled output. The guard can also revoke a permit through the config, but cannot move the
  attestor's stake directly.

### 5.3 `AttestationCommitment.es`

| Field | Content |
|---|---|
| `tokens(0)` | attestor NFT, amount 1 |
| `tokens(1)` | stake token |
| R4 | `eventId` (32 B) |
| R5 | `blake2b256(address_hash ‖ nftId)` — binds the public payload to the attestor |
| R6 | `block_height` (`Long`) — Monero inclusion height, for indexers; already committed in `R4` |
| R7 | `attestorOwner` — matches `AttestorPermit.R4` (33-byte pubkey or script hash); names the permit that receives the NFT and stake back |

`R7` is an addition to the generic three-register commitment of `ergo-intents-crosschain.md` §3.3. It is
needed because the commitment's `redeem` path is permissionless after expiry and must know which permit to
return the NFT and stake to.

Paths:

**`aggregate`** — permissionless; consumes the commitment and creates the aggregate. Checks:

- `OUTPUTS(0).propositionBytes == ATTEST_SCRIPT_HASH`.
- `OUTPUTS(0).R5 == SELF.R4` — the aggregate's `eventId` is this commitment's event.
- `blake2b256(OUTPUTS(0).R6 ‖ SELF.tokens(0)._1) == SELF.R5` — the aggregate's `address_hash` matches
  this attestor's payload digest.
- `OUTPUTS(0).R7 == INPUTS.filter(_.propositionBytes == COMMITMENT_SCRIPT_HASH).size` — the count is the
  number of genuine commitments in the transaction — and `OUTPUTS(0).R7.toLong >= config.R5[0]`
  (`MIN_ATTESTATIONS`; `R7` is `Int`, the config entry is `Long`).
- `OUTPUTS(0).R4 == blake2b256(concat of the NFT ids of those commitments, input order)` — the
  participant digest is verified, not advisory.
- A `PoolConfig` data input is present and identified by the compile-time `POOL_CONFIG_NFT`;
  `SELF.tokens(0)._1` is in its approved list and `SELF.tokens(1)._2 >= minStake`. This is the check that
  a direct commitment creation cannot bypass the permit. It runs at aggregation, because a box's script
  only executes when the box is spent, not when it is created.
- The NFT and stake appear in a permit output with `R4 == SELF.R7` (`OUTPUTS(1)`/`OUTPUTS(2)`, indices
  fixed by the implementation, as in Rosen's `Commitment.es`); no stake is stranded.

The `INPUTS.filter` **must test `propositionBytes` before touching registers**, or the reducer evaluates
registers on foreign boxes (`vault-contract.md` §4). This is the same discipline as Q8 in the cross-chain
spec.

**`redeem`** — permissionless after `SELF.creationHeight + commitmentExpiry`; returns the NFT and stake to
the permit named by `SELF.R7`. The permit's own script enforces the owner's signature, so a third party can
trigger the return but cannot redirect it. This is the exit if no aggregate forms.

**`topUp`** — optional in v1; adds stake without changing R4–R7.

### 5.4 `Attestation.es` (the aggregate)

| Register | Content |
|---|---|
| R4 | participant digest |
| R5 | `eventId` |
| R6 | `address_hash` |
| R7 | participant count |

Only spend path: **`replicate`** —

```
OUTPUTS(0).propositionBytes == SELF.propositionBytes
OUTPUTS(0).R4 == SELF.R4
OUTPUTS(0).R5 == SELF.R5
OUTPUTS(0).R6 == SELF.R6
OUTPUTS(0).R7 == SELF.R7
OUTPUTS(0).value >= SELF.value
```

No `proveDlog`; anyone may replicate. The aggregate is read as a **data input**, never consumed by the
fill. Its script exists to prevent the payload from being tampered with after creation, not to gate
creation — creation is validated by the commitments.

### 5.5 MM contract

No change. The fill path of `ergo-intents-crosschain.md` §3.4/§5.5 already requires exactly one data input
with:

- `propositionBytes == ATTEST_SCRIPT_HASH`,
- `R5 == note.eventId`,
- `R7.toLong >= SELF.R6` (the MM's `minAttestations`).

The Monero `address_hash` is inside `R6` of the aggregate, and `R6` is committed by `eventId`; the MM does
not need to check it separately. The note format (`eventId(32) ‖ amount(8) ‖ recipient`) is unchanged.

The MM should still verify the bundle off-chain (§6.4) before signing. The contract check proves the
event exists; it does not prove the XMR amount matches the price the MM agreed to. That is the MM's
underwriting decision, and its signature is the commitment.

### 5.6 Parameters

| Parameter | Where | v1 value |
|---|---|---|
| `MIN_ATTESTATIONS` | pool script / config | deployment choice, e.g. 3 |
| `COMMITMENT_SCRIPT_HASH` | commitment/aggregate, compile-time | pinned |
| `ATTEST_SCRIPT_HASH` | MM script, compile-time | pinned |
| `commitmentExpiry` | config R5[2] | e.g. 720 blocks (~24h) |
| `unbonding` | config R5[3] | e.g. 720 blocks |
| `minStake` | config R5[1] | deployment choice |
| `N` confirmations | off-chain policy | 10 |

The MM's `minAttestations` (MM box R6) is independent and may be higher than the pool's
`MIN_ATTESTATIONS`; the aggregate must satisfy both.

---

## 6. Off-chain components

### 6.1 `monero-verifier`

A small service (Rust recommended; Scala acceptable) that:

- decodes and validates Monero addresses;
- computes `address_hash` and `eventId` with the shared encoder;
- calls `monerod` for the transaction, its height and the current height;
- calls `monero-wallet-rpc`'s `check_tx_proof` for the proof (v1);
- applies the confirmation policy;
- checks the replay registry;
- returns a signed verification result or a rejection reason.

Use the reference wallet RPC, not a reimplementation, until an FCMP++-aware native verifier exists. A
native verifier is a later optimisation, not a v1 requirement.

### 6.2 `attestor-api`

```
POST /v1/attest
```

Request = the bundle in §4.1. Response:

```json
{
  "event_id": "<64 hex>",
  "address_hash": "<64 hex>",
  "status": "accepted",
  "reason": null,
  "commitment_tx": "<unsigned or signed Ergo tx>"
}
```

- Idempotent by `(txid, invoice_id)`.
- Redact the full address from logs; it is not needed for debugging.
- Return a stable rejection code (`bad_address`, `bad_proof`, `wrong_amount`, `unconfirmed`, `replay`,
  `bad_height`) so the user can fix the bundle without guessing.
- The attestor operator may require an off-chain fee before returning the commitment transaction. v1 does
  not enforce this on-chain.

### 6.3 `aggregator`

Watches commitments for a given `eventId`, groups them, and builds the aggregate transaction when
`count >= MIN_ATTESTATIONS`. Permissionless: anyone can run it.

The transaction has the commitments as inputs, the `PoolConfig` as a data input, the aggregate at
`OUTPUTS(0)`, and one permit output per attestor (returning the NFT and stake). It must include only
commitments for the same `eventId`; mixing events fails every commitment's `aggregate` path. The
aggregator needs the `address_hash` for the aggregate's R6 and the participant digest for R4: it reads
both from the canonical event returned by `GET /v1/event/{eventId}` and from the commitments' NFT ids. It
never needs the full address.

It also replicates the aggregate before storage rent and monitors its liveness.

### 6.4 `mm-verify`

A CLI/library the MM runs before signing:

```
mm-verify --bundle bundle.json --expected-amount 1.5 --expected-address <address>
```

It repeats §4.2 checks 1–8, including the registry, and prints the `eventId`. The MM puts that `eventId`
in the note. The MM is the backstop for a double claim, so it must not delegate the registry check.

### 6.5 User proof tool

A thin wrapper around the Monero wallet:

```
monero-proof --txid <txid> --address <address> --invoice <hex> --out bundle.json
```

It calls `get_tx_proof`, builds the canonical message, and writes the bundle. The user never shares the
view key.

### 6.6 Data availability

The off-chain bundle (address, txid, proof, amount, height) must remain retrievable for as long as the
attestation matters. "Off-chain" is not the same as "public", so the availability layer is split:

- **Full bundle.** Stored by the attestor API and exposed as `GET /v1/event/{eventId}` to the parties
  (user, MM, attestors), not publicly. It contains the full address and the proof.
- **Canonical event.** The binary `event_bytes` (address hash, invoice, txid, amount, height) can be
  published to IPFS/Arweave for public audit. It does not contain the full address, but it does reveal the
  txid and amount.
- **Private audit.** Publish only the `eventId` and an encrypted bundle; the MM and attestors hold the
  decryption key.

The `eventId` is the hash of the canonical event, not of the JSON, so a verifier can recompute it from any
faithful re-encoding. Without some opening, the on-chain `address_hash` and `eventId` cannot be tied to a
Monero transaction. That is the privacy/data-minimisation trade: the chain stores commitments, the
selected data layer supplies the opening.

---

## 7. Trust model

| Actor | Can | Cannot |
|---|---|---|
| User / payer | choose address and invoice; generate a proof; submit the bundle | forge a proof; change the address hash after the fact |
| Attestor | verify a proof; post a commitment | move MM funds; change the event payload; double-attest a txid if the registry is enforced |
| Aggregator | assemble commitments; replicate the aggregate | alter `eventId` or `address_hash` without breaking the commitment digests |
| MM | sign notes; verify the bundle; set `minAttestations` | change the attested event; redirect the note |
| Filler | assemble the fill | redirect the recipient or amount (the MM's Schnorr binds them) |
| Chain observer | see `eventId` and `address_hash` | see the full address, txid, amount or proof without the bundle |

The pool's trust assumption is the same shape as the cross-chain spec §7: the attestors are trusted to
report foreign-chain facts, not to move funds. A compromised quorum can fabricate a payment. The MM's
`minAttestations`, the stake, and governance are the mitigations.

### 7.1 Failure modes

| Failure | Result | Mitigation |
|---|---|---|
| No quorum | MM box waits, then reclaims after `redeemDeadlineHeight` | expiry + reclaim path |
| Reorg after attestation | XMR payment disappears; MM paid out | `N` confirmations; reorg monitoring; stake |
| Same txid, two invoices | double claim | §4.4 registry; MM check |
| Wrong address | proof fails or `address_hash` mismatch | §4.2 checks |
| Wrong amount | MM overpays | MM verifies bundle; exact-equality check |
| Fake commitment | aggregate accepts a box with the right registers | commitment script pin + config check |
| Stale commitment | old event aggregated late | `commitmentExpiry`; MM deadline |
| FCMP++ proof format | verifier rejects valid proofs | versioned verifier; feature flag |

---

## 8. Privacy

- The full address is shared only with the attestors and the MM. It never touches Ergo.
- `address_hash` is salted by `invoice_id`, so two payments to the same address produce unrelated
  on-chain hashes.
- The txid, amount and block height are inside `eventId`, not in `R6` (thin payload). An observer cannot
  recover them from the chain alone; the availability layer (§6.6) decides whether the canonical event is
  public.
- The proof reveals the payment to the verifier, not to the chain. The verifier learns the amount sent to
  the address; that is the intended disclosure.
- **Never share the private view key** to prove one payment. It reveals every incoming payment to the
  address and all subaddresses (`monero-view-keys-and-payment-proofs.md` §4.6).
- If stable-address auditability is required, the pool can use the unsalted hash; document that it links
  all payments to the same address.

---

## 9. Implementation phases

| Phase | Deliverable | Exit criterion |
|---|---|---|
| **0 — pin the format** | §3 schema, Kotlin reference encoder, independent Python cross-check, test vectors (§10.1); detailed in `phase-0-monero-encoding.md` | Kotlin and Python produce identical `address_hash` and `eventId` for every vector; Scala/Rust/TS ports later |
| **1 — single attestor** | `monero-verifier`, `attestor-api`, single-attestor commitment (`k = 1`), MM fill test | a mainnet Monero payment fills an MM box on Ergo mainnet (small capped amount); wrong address/txid/message/proof rejected; full address absent from the Ergo tx |
| **2 — quorum** | `PoolConfig`, `AttestorPermit`, `AttestationCommitment`, `Attestation`, aggregator | tests 10.3 and 10.4 green; `k-1` fails; fake commitment rejected; NFT/stake return to permits |
| **3 — economics and governance** | stake/reward policy, guard-gated config, monitoring, manual slashing | a 3-of-5 pool runs 30 days on mainnet without stuck funds |
| **4 — FCMP++** | versioned verifier, `B' = xG + yT` address support | legacy and FCMP++ vectors both pass; the proof version is negotiated, not assumed |

Phase 1 is deliberately a single attestor: it proves the Monero verification and the Ergo integration
without the quorum machinery. Phase 2 is the full §5 design. Phase 3 can reuse Rosen's
`GuardSign`/`RepoConfig` pattern or a simpler pool config; the spec does not require X-RWT.

---

## 10. Test matrix

### 10.1 Encoder vectors

- 10.1.1. Standard mainnet address → `address_hash` for a fixed `invoice_id`.
- 10.1.2. Subaddress → `address_hash`; the same address with a different invoice gives a different hash.
- 10.1.3. Integrated address → rejected (77 bytes).
- 10.1.4. Address with a bad checksum → rejected.
- 10.1.5. Full event → `eventId`, byte-for-byte against the reference encoder.
- 10.1.6. Encoder cross-check: Kotlin and an independent Python implementation produce identical outputs
  for all vectors; Scala/Rust/TS are later ports of the same vectors.
- 10.1.7. A one-bit change in any field changes `eventId` (no field is omitted from the hash).

### 10.2 Verifier

- 10.2.1. Valid `InProof` (view key) → accepted.
- 10.2.2. Valid `OutProof` (tx key) → accepted.
- 10.2.3. Wrong address → rejected.
- 10.2.4. Wrong txid → rejected.
- 10.2.5. Wrong message/invoice → rejected.
- 10.2.6. Wrong amount → rejected.
- 10.2.7. Transaction below `N` confirmations → rejected.
- 10.2.8. Transaction height differing from the bundle → rejected.
- 10.2.9. Replayed `(txid, invoice_id)` → idempotent: the same `eventId` is returned and no second
  commitment is produced.
- 10.2.10. Same txid, different invoice → rejected by the registry.
- 10.2.11. Reorged transaction → the old bundle fails the height/confirmation check.
- 10.2.12. FCMP++ version byte → routed to the versioned verifier; unknown version rejected.

### 10.3 Contracts

- 10.3.1. Permit `commit` creates a commitment with the right NFT, stake, R4–R7.
- 10.3.2. Commitment without the approved NFT → fails.
- 10.3.3. Commitment with stake below `minStake` → fails.
- 10.3.4. `aggregate` with `k` genuine commitments → succeeds; aggregate R5/R6/R7 correct.
- 10.3.5. `aggregate` with `k-1` → fails.
- 10.3.6. Two commitments bearing the same NFT → fails (NFT amount 1).
- 10.3.7. Aggregate whose R5 differs from a commitment's R4 → fails.
- 10.3.8. Aggregate whose R6 does not hash to a commitment's R5 → fails.
- 10.3.9. Aggregate whose R7 is not the commitment count → fails.
- 10.3.10. Aggregate whose R4 is not the participant digest → fails.
- 10.3.11. A fake commitment with the right registers but a foreign script → fails.
- 10.3.12. NFT and stake do not return to a permit → fails.
- 10.3.13. Commitment `redeem` before expiry → fails; after expiry → succeeds.
- 10.3.14. Aggregate replication preserves R4–R7; a mutation → fails.
- 10.3.15. Fill with the aggregate as a data input, `R7 >= k`, `R5 == note.eventId` → succeeds.
- 10.3.16. Fill with no aggregate data input, or two matching aggregates → fails.

### 10.4 End-to-end

- 10.4.1. Monero mainnet payment to a subaddress → proof → commitment → aggregate → MM fill.
- 10.4.2. The same flow with an `OutProof` from the sender.
- 10.4.3. The full address does not appear in any Ergo box register, context var or script.
- 10.4.4. Two intents using the same Monero address produce different `address_hash` values.
- 10.4.5. A reorg (simulated in the verifier's mocked chain — one cannot be induced on mainnet) invalidates the old bundle.
- 10.4.6. The MM rejects a bundle with the wrong amount before signing.

---

## 11. Open questions

**Q1 — Flow: after-payment or intent-first?** The current note format commits to `eventId`, which includes
the txid; the MM can only sign after the payment exists. That is v1. An intent-first flow (MM quotes
before payment) needs a stable `intentId` (address hash, invoice, amount, recipient, deadline), a note
format change, and an aggregate register for the intent binding (R8 is free). Recommend v1 after-payment,
v2 intent-first.

**Q2 — Thin or fat on-chain payload?** Thin (`R6 = address_hash`) matches "address hash only" and
minimises disclosure. Fat (`R6 = event_bytes`) makes the event auditable without the bundle. Recommend
thin: publish the canonical event (no full address), keep the full bundle permissioned (§6.6).

**Q3 — Stable or salted address hash?** Salted by invoice (default) prevents cross-intent linkability.
Stable supports address-level audit. The choice is per pool; document it.

**Q4 — Amount in the event?** v1 includes `amount_piconero` inside `eventId`, so the event is
self-contained and the MM can check it. A privacy variant could commit to `H(amount ‖ invoice)` and keep
the amount in the bundle. Recommend include in v1.

**Q5 — Confirmation depth.** 10 (standard) or 20 (conservative for large trades)? Recommend 10, with a
per-trade override the MM enforces.

**Q6 — Stake token.** ERG (simple), a dedicated pool token, or X-RWT (Rosen coupling)? Recommend ERG for
a standalone Monero pool.

**Q7 — Double-claim registry.** Off-chain signed registry in v1, on-chain AVL nullifier in v2. The registry
is the only thing standing between "same payment, two invoices" and a double fill. Decide before Phase 2.

**Q8 — Attestation fee.** Off-chain in v1. On-chain per-commitment fee or periodic reward distribution in
Phase 3. The commitment expiry means an attestor who is never aggregated gets its stake back but no fee;
the fee model must account for that.

**Q9 — Governance.** Guard-gated `PoolConfig` (Rosen-style) or RSN-holder election off-chain? The contracts
only need an approved NFT list and a threshold; the election mechanism is separate, as in
`ergo-intents-crosschain.md` §3.5. Note the timing consequence: the config check runs at aggregation, so
removing an attestor between commitment and aggregation makes their pending commitments unaggregatable.
Schedule removals after the commitment-expiry window, or snapshot the approved set into the commitment
(R8/R9 are free) if retroactive validity is wanted.

**Q10 — FCMP++ timing.** The current `check_tx_proof` is not guaranteed to work unchanged after FCMP++.
Keep the verifier behind a version flag and do not deploy a "final" proof format until the post-FCMP++
format is specified.

---

## 12. Sources

- `~/ergo/intents/monero-view-keys-and-payment-proofs.md` — the proof model, `InProof`/`OutProof`,
  verification inputs, FCMP++ changes, the warning against view-key disclosure.
- `~/ergo/intents/ergo-intents-crosschain.md` — §3.1 (why EIP-0023's averaging pool is not an event
  service), §3.3 (commitment/aggregate), §3.4 (the MM's data-input check), §5.2 (note format), §5.5
  (fill path), §12 (test-matrix style).
- `~/ergo/rosen/contract` (`dev`, tag `7.1.1-4302d8d`) — `Commitment.es` (permissionless aggregation,
  `myWIDCommitments.size == 1`), `EventTrigger.es` (aggregate payload/count), `RwtRepo.es` (permit
  creation), `RepoConfig.es` / `GuardSign.es` (guard-gated parameters).
- `~/ergo/oracle-core` — the singleton-NFT identity and reward substrate; not the refresh contract, which
  averages prices (`ergo-intents-crosschain.md` §3.1).
- `~/ergo/sigmastate-interpreter/core/shared/src/main/scala/sigma/data/SigmaConstants.scala` — size
  limits (`MaxPropositionBytes`, `MaxBoxSize`, `MaxTokens`).
- Monero source references for `get_tx_proof` / `check_tx_proof`, output scanning and subaddress
  derivation are listed in `monero-view-keys-and-payment-proofs.md` §11.

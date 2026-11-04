# Ergo Intents — Cross-Chain Settlement Layer (draft for ErgoScript implementation)

*Companion to `ergo-intents.md`, not a replacement. That document specifies the **same-chain** venue-side
OFFER box and is authoritative for it; nothing here changes it. This document adds the cross-chain leg,
the market-maker-facing contract, and the oracle service that both depend on.*

*Design origin — kushti's early draft, "Ergo Intents" (preserved verbatim in
[`seed/rosen-intents-draft.md`](seed/rosen-intents-draft.md)): UTXO is already intent-friendly (the ErgoScript
whitepaper's atomic exchange is an intent at the ErgoTree level); the open questions are cross-chain,
market-maker participation, and UX. The draft's central move — "for cross-chain events, we can use
contracts from oracle pools, but make the oracle operator group chosen from pools of RSN holders" — is
adopted in §3 and sharpened in §3.5, where it turns out to be partly off-chain.*

**Status:** specification draft. No ErgoScript written or compiled for the MM contract or the attestation
contract. §11 lists the open questions. §12 is the test matrix. Do not cite any figure or guarantee from
this document externally until the contracts compile and the matrix is green.

---

## 1. Scope

Three settlement cases, distinguished only by whether the counter-leg lives on Ergo:

| Case | Leg A | Leg B | v1? |
|---|---|---|---|
| **A — same-chain** | on Ergo | on Ergo | **specified in `ergo-intents.md`**, not repeated |
| **B — one Ergo leg** | on Ergo | off Ergo (e.g. rsBTC for BNB on BSC) | **this document, §5** |
| **C — no Ergo leg** | off Ergo | off Ergo (e.g. BNB on BSC for ETH on Ethereum) | **analysed and deferred, §6** |

What this document specifies: the **MM collateral contract** for case B (§5), the **oracle attestation
contract** it depends on (§3.3), the **note format** (§5.2), the trust model (§7), and the constraints
(§10). The off-chain market layer is specified only as far as §8 needs it for the auction to make sense.

**Case A is deliberately not restated.** `ergo-intents.md` already fixes the same-chain box, its register
layout, its context-var-first path discriminator and its 14-case test matrix. Case B shares case A's
lineage tag and its no-custodian property; everything else differs.

Terminology, following the draft:

- **maker** — the party posting the collateral box. In case B this is a market maker (MM). The draft's
  convention is adopted: a *user's* order is called a "maker order" even when the user is not an MM,
  because from the chain's perspective it is posted and committed, not filled. Where this document means
  the market maker specifically it says **MM**.
- **filler** — the party assembling the fill transaction. Permissionless; need not be the taker.
- **taker / recipient** — the party receiving the Ergo leg, named in the note.
- **attestor** — an oracle that has staked and posts an event attestation. Distinct from the guards in
  `rosen-bridge` (§3.5).

---

## 2. Why a separate document

`ergo-intents.md` §9 commits, in writing, to these non-goals: **not a cross-chain bridge**, **no pooled
ledger**, **no taker-side intent signature**. This document keeps the no-pooled-ledger and
no-custodian properties — they are the reason the construction is worth doing — but it necessarily gives
up the "same-chain only" non-goal.

The draft is explicit that case C "is maybe not required at the moment", so §6 is analysis, not a
specification. Do not read §6 as a commitment.

---

## 3. The oracle service

### 3.1 Why neither service can be used as deployed

Two candidate services were read in source: the oracle pool (EIP-0023, `~/ergo/oracle-core`, `eips@eip23`)
and the Rosen watcher set (`~/ergo/rosen/contract`). Neither ships an event-attestation primitive, for
different reasons.

**An oracle pool certifies a number, not an event.** Both reference implementations publish exactly one
quorum-authenticated value per epoch:

| Version | Quorum output | Enforced in |
|---|---|---|
| 1.0 (`master`, `smart-contracts/v0.2/`) | mean of oracle datapoints | `live_epoch.es`: `OUTPUTS(0).R4[Long].get == average` |
| 2.0 (`develop`, v2.0.6) | mean of oracle datapoints | `refresh_contract.es`: `poolOut.R4[Long].get == average` |

Everything else in the pool box is *not* quorum data. In 2.0 the refresh contract constrains only `R4` and
`R5`; `R6`–`R9` are written by whichever single oracle submits the refresh
(`proveDlog(dataPoints(spenderIndex).R4)`), so a payload parked there is one operator's word, not the
quorum's.

Four mismatches follow:

- **Cardinality.** A pool refreshes at most once per epoch (`epochOver`), so it certifies one fact per
  epoch. An event is a point-in-time fact with an identity.
- **Semantics.** The rule is `average = sum / size` bounded by `maxDeviationPercent`, not "k of n observed
  X". For a boolean the mean is meaningless.
- **Payload.** `Rate(i64)`. No register can hold a txid, an amount and a recipient.
- **No zero.** 1.0 enforces `OUTPUTS(0).R6[Long].get > 0`; 2.0 seeds the sortedness fold with
  `startData = 1L`, with the same effect. **A "did not happen" vote is unrepresentable**, so the only
  expressible event signal is unanimity-by-presence.

The encodings that almost work, and why each fails:

| Encoding | Fails because |
|---|---|
| Bit (`1` = happened) | One event per epoch, destroying that epoch's price datapoint; "no" cannot be posted; the epoch→event mapping lives off-chain in the MM's note |
| Cumulative counter | Monotone, therefore replayable; identifies neither event nor amount |
| 64-bit hash prefix of `eventId` | Needs `maxDeviationPercent = 0`, because `lastData * maxDeviationPercent / 100` overflows for large 64-bit values and overflow fails the script; binds only a prefix, and still one event per epoch |
| Payload in pool `R6`–`R9` | Written by the refresh submitter, not the quorum |
| Payload in oracle `R7`–`R9` | Per-oracle, never cross-checked, ignored by refresh |

A pool is therefore the right primitive for a **numeric** fact about a foreign chain ("balance of address
X", "height of chain Y") and the wrong one for a transfer. A balance is state, not an event: it stays above
threshold, so it cannot prove that a particular payment happened.

**Rosen's `EventTrigger` has the right shape and the wrong lifecycle.** It does carry a full payload in
`R5` (`Coll[Coll[Byte]]`, twelve fields, amounts as 8-byte big-endian) and a participant count in `R7`.
But it has only two spend paths — payment, which requires a Lock box (guard multisig) among `INPUTS`, and
fraud, which requires a Cleanup NFT plus a delay — and the guard service consumes it as part of the normal
bridge payout. A filler can use it only as a data input, and it is destroyed exactly when the MM's
obligation becomes actionable. Its payload is also bridge-specific: addresses are UTF-8 strings, so
`toAddress` cannot be linked on-chain to a recipient's `propositionBytes`.

### 3.2 What is reused

- **Singleton-NFT identity with key rotation.** `oracle_contract.es` lets the owner replace `R4` (its
  pubkey) and rewrite `R4`–`R9`; identity is the NFT, not the key. §3.3 depends on this.
- **Distinctness by NFT conservation.** A second attestation from one operator would need a second copy of
  a token of amount 1. `Commitment.es`'s `myWIDCommitments.size == 1` is the same idea in another encoding.
  **No `distinct` operator exists in ErgoScript and none is needed.**
- **Permissionless aggregation.** `Commitment.es`'s trigger-creation branch is a bare
  `sigmaProp(allOf(...))` with no `proveDlog`: anyone may assemble the aggregate once enough commitments
  exist, and cannot alter the payload, because every commitment binds it.
- **Reward mechanics.** Two reward tokens per datapoint, one to the provider and one to the collector
  (`refresh_contract.es`).
- **Governed parameters.** `ballot_contract.es` and `RepoConfig.es` for changing the set and the threshold.

What is new is an event-attestation pair with a two-stage lifecycle, §3.3.

### 3.3 `AttestationCommitment.es` and `Attestation.es` — new work

**Stage 1 — commitment, one per attestor per event.**

| Field | Where | Content |
|---|---|---|
| attestor identity | `tokens(0)` | attestor NFT, amount 1 |
| stake | `tokens(1)` | X-RWT, amount `>= RepoConfig.R4(0)` |
| event id | R4 | `blake2b256(canonicalEventPayload)`, 32 B |
| payload digest | R5 | `blake2b256(canonicalEventPayload ++ attestorNftId)` |
| event height | R6 | foreign block height, `Long`, for freshness |

Two token layers, not one. Identity is a singleton NFT because it must survive key rotation
(`oracle_contract.es`); stake is fungible X-RWT because eligibility is a quantity, not an identity. Rosen
collapses both into `R4 = WID` plus an X-RWT balance and enforces distinctness by filtering `INPUTS` on
`WID`. Keeping them separate means distinctness is ledger-enforced by the NFT and the aggregation contract
never filters for identity.

Paths: `commit` (owner, spends the attestor's permit, which releases the NFT and the staked X-RWT into the
commitment), `redeem` (owner, returns both to a permit if no aggregate forms), `aggregate` (permissionless).

**Stage 2 — aggregate, one per event, created permissionlessly.**

| Field | Where | Content |
|---|---|---|
| participant digest | R4 | `blake2b256(concatenated attestor NFT ids)` |
| event id | R5 | the same 32 B as every commitment it consumes |
| payload | R6 | `Coll[Coll[Byte]]`, the canonical payload, for audit and indexers |
| participant count | R7 | `Int` |

`Attestation.es` enforces, on creation: every commitment input carries an attestor NFT; every
commitment's `R4` equals the output's `R5`; every commitment's `R5` equals
`blake2b256(payload ++ itsNftId)`; `R7` equals the number of commitment inputs; and
`R7 >= MIN_ATTESTATIONS`.

Distinctness is enforced **per input, not by the aggregate**. Each commitment's own script requires
`INPUTS.filter(sameScript && sameNft).size == 1`, exactly as `Commitment.es` does with
`myWIDCommitments.size == 1`. Since every input enforces uniqueness of its own identity, the aggregate
needs no set comparison — which is what keeps it inside the `distinct`-less opcode set.

On aggregation, each consumed commitment's identity NFT and X-RWT return to a permit box for that
attestor, matching `Commitment.es`'s `WIDs`/permit-output rewrite. No stake is stranded in the aggregate,
which holds ERG only. `MIN_ATTESTATIONS` is a compile-time constant of the deployment — the script hash is
pinned by §3.4 anyway, so the threshold cannot be lowered without a new MM script, and putting it in a
register would only create a second place to get it wrong.

The aggregate has **no payload-changing spend path**. Its only spend path replicates it into an identical
box (`propositionBytes`, `R4`, `R5`, `R6`, `R7` preserved, value `>= SELF.value`), so an attestation
persists and can be re-funded against storage rent. It is read as a **data input**, never consumed.

### 3.4 What the MM contract reads

The MM contract (§5) requires **exactly one** box among `CONTEXT.dataInputs` satisfying all:

- `propositionBytes == ATTEST_SCRIPT_HASH` — compile-time constant.
- `R5[Coll[Byte]].get == note.eventId` — the event named in the note (§5.2).
- `R7[Int].get.toLong >= SELF.R6[Long].get` — the MM's chosen quorum, `minAttestations`.

"Exactly one" matters: with two matching aggregates the selection would be ambiguous, and ambiguity in a
spend condition is how paths get confused (`vault-contract.md` §3.3).

No attestor key list, no pool NFT, and no per-attestor loop. Distinctness and NFT custody are enforced
inside `Attestation.es`, so pinning its script hash is sufficient. An earlier draft of this section
filtered k separate boxes out of `INPUTS`, which needed a second pin and made Q8 (proposition size) a live
risk on the fill path; a single filter over `dataInputs` replaces it.

### 3.5 "Operators chosen from RSN holders" — where each half lives

The draft's phrasing is implementable, but not as a single on-chain rule. Rosen already splits it into
three layers, and the split is worth copying:

| Layer | Mechanism | Enforced in |
|---|---|---|
| **Eligibility** | burn an X-AWC NFT (and post RSN collateral when `RepoConfig.R4(5) > 0`) to mint an X-RWT permit; a commitment must carry the identity NFT and at least `RepoConfig.R4(0)` X-RWT | on-chain — `RwtRepo.es` (permit creation), `Commitment.es` (per-commitment stake) |
| **Set and quorum parameters** | `RepoConfig.R4 = [rwtPerCommitment, quorumPct, offset, maxApproval, collateralErg, collateralRsn]`, updated under `atLeast(updateSignCount, guardKeys)` | on-chain — `RepoConfig.es`, `GuardSign.es` |
| **Who the guards are** | election by RSN holders | off-chain, recorded on-chain in the guard box |

So the honest statement is narrower than "not implementable on-chain": stake-gating and quorum parameters
*are* contracts, and only the election of the set is governance. The one thing that genuinely cannot be
asked on-chain is the global set of RSN holders — enumerating token holders requires a UTXO scan, and
approximating it requires a mutable registry box, which `ergo-intents.md` §2 excludes.

**Consequence for this document:** the MM box carries no attestor keys, because attestors post commitments
rather than signing fills (§5.4). That is what keeps it inside six registers.

---

## 4. Why case B needs no custodian

`ergo-intents.md` §4 commits to "no pooled balance sheet and no custodian". `rosen-port` was studied as
the counter-example: it is a custodial batch bridge whose "container" is a Postgres row, whose guarantees
are all off-chain DB state checks, and whose double-spend protection is a TOCTOU race
(`PortBridger.onBeforeExecute` reads status, `onAfterExecute` writes it, nothing in between).

Case B does not inherit that. The MM's collateral sits in a **script-governed box on Ergo**, and the fill
condition is a spend condition evaluated by consensus. Nobody can move it. The oracle service is trusted
only to *report facts about foreign chains* — never to direct funds. That is a strictly weaker trust
assumption than "trusted with the money", and it is the reason this construction is worth doing even
though it looks structurally like `rosen-port` with a contract stapled on.

---

## 5. Case B — the MM collateral contract

### 5.1 The box

**Tokens:** exactly one secondary token kind — the MM's collateral (rsBTC, or any Ergo token).
**Value:** 0.01 ERG default, matching `vault-contract.md` §3.1.

Registers R0–R3 are protocol-fixed. R4–R9 are free — six total, and this box uses **six**:

| Reg | Type | Content |
|---|---|---|
| R4 | `Coll[Byte]` | `noteCommitment` = `blake2b256(noteBytes)`. Binds the box to exactly one note (§5.2). Also the tag carried into the fill output. |
| R5 | `Long` | `redeemDeadlineHeight`. Fill is valid only while `HEIGHT <= R5`. |
| R6 | `Long` | `minAttestations` — k. Quorum required in the aggregate (§3.4). |
| R7 | `Long` | `refundUnlockHeight`. `0` = no refund announced. Set by the announce action to `HEIGHT + COOL_OFF`. |
| R8 | `Coll[Byte]` | `mmPubKey` — 33 B compressed secp256k1 point, stored raw and `decodePoint`ed in-script (`vault-contract.md` §3.2: sigma 6 cannot lift a `GroupElement` constant out of a `Coll[Byte]` register). |
| R9 | — | free. Reserved for the AVL tree of §9 if Q5 is taken up. |

The collateral token id is **not** a register: it is `SELF.tokens(0)._1`, and `Collateral.es:30-36`
shows the defensive form (`if (SELF.tokens.size > 1) { check } else { true }`) for tolerating a
zero-token box rather than throwing on `tokens(1)`.

`COOL_OFF` is a compile-time constant. §5.5 argues the draft's 12-hour value is an
economic commitment rather than a safety property, and says what changes if that is rejected.

### 5.2 The note

The note is an **off-chain byte blob signed by the MM with Schnorr**. It is not stored on-chain; its
32-byte commitment is (R4). Layout, fixed offsets:

```
offset  size  field
0       32    eventId        blake2b256(canonicalEventPayload)
32       8    amount         collateral units owed to the recipient, Long big-endian
40      var   recipient      the raw `propositionBytes` of the intended recipient
```

`canonicalEventPayload` is defined by the attestation service (§3.3) and is opaque to the MM contract —
the contract never parses it. Only `eventId` crosses the boundary, and the attestors are the party that
computed it from the real foreign-chain event.

`redeemDeadlineHeight` and `minAttestations` are deliberately **not** in the note. They live in the box
(R5, R6) so the chain, not the note, is the authority on timing and quorum. Keeping them in one place
removes a class of note/box desync bug.

The recipient bytes are compared with `==` against `OUTPUTS(fillIdx).propositionBytes` — no decoding, no
`byteArrayToBigInt`. v1 constrains `recipient` to 33 bytes (a compressed P2PK point). Wider recipient
types are **open question Q4**.

### 5.3 Order of operations

1. MM and taker agree terms off-chain, including **which oracle pool** will attest (draft: "before
   creating an order, user and market-maker agree on oracles being used, from the active pool").
2. MM chooses `redeemDeadlineHeight` (§5.5 for how) and `minAttestations` (pool's policy).
3. MM signs the note: Schnorr over `noteBytes`, challenge binding `mmPubKey`.
4. MM publishes the box with R4 = `blake2b256(noteBytes)`, R8 = `mmPubKey`, the collateral tokens.

Because R4 commits to the note, **one box serves exactly one note**. A large order that wants streaming
fills is served by **many boxes** — the draft's "if order is big a lot of order contracts could be created
on-chain for streaming swaps". Collapsing many notes into one box requires per-note spent-state, i.e. an
AVL tree, and is deferred (**open question Q5**, `basis.es` is the precedent, §9).

### 5.4 Context variables

| Var | Type | Path | Content |
|---|---|---|---|
| 0 | `Int` | all non-reclaim | `action`: `0` = fill, `1` = announce refund. Absent on reclaim txs. |
| 1 | `Int` | fill | `fillOutIdx` — index into `OUTPUTS` of the delivery box. |
| 2 | `Int` | fill | `selfOutIdx` — index into `OUTPUTS` of the continuing MM box (the collateral remainder). |
| 3 | `Coll[Byte]` | fill | `noteBytes` (§5.2). |
| 4 | `Coll[Byte]` | fill | `noteSig` — MM's Schnorr signature: `a(33) ‖ z(33..)` over `noteBytes`. |

The **presence of var 0** is the path discriminator, per `vault-contract.md` §3.3's regression: the proof
reducer evaluates every `val` of every block it enters, so a reclaim transaction must be able to reach its
branch without materialising var 3/var 4. Reclaim and announce txs therefore supply **no context variables
at all** — announce is a pure `proveDlog(R8)` spend.

Attestors **do not sign the fill**. Their attestation is the aggregate box from §3.3, supplied as a **data
input**. That is deliberate on three counts: the fill stays permissionless to assemble, the attestors need
not be online per fill, and the attestation survives the fill instead of being consumed by it. The binding
is split — the aggregate binds `eventId` and the payload, the MM's Schnorr binds `amount` and `recipient` —
so a hostile filler holding a valid attestation for a real event cannot redirect it, because the note fixes
both fields. **Open question Q2** asks whether that split is sufficient or whether attestors should instead
co-sign `eventId ‖ amount ‖ recipient`, at the cost of being online per fill.

### 5.5 Spending paths

**Discriminator: var 0 presence first, height second.** This is the `vault-contract.md` §3.3 ordering and
it is load-bearing here too.

```
if getVar[Int](0).isDefined  ->  var0 == 0 ? PATH FILL
                                 var0 == 1 ? PATH ANNOUNCE
else                          ->  PATH RECLAIM
```

**PATH FILL — anyone delivers the counter-leg's proof.**
- `HEIGHT <= SELF.R5[Long].get` (fill window still open)
- MM's Schnorr signature valid over `noteBytes` under `decodePoint(SELF.R8[Coll[Byte]].get)` (§5.6)
- the aggregate data input (§3.4) with `R5 == note.eventId` and `R7 >= SELF.R6[Long].get`
- output at `fillOutIdx`:
  - `tokens(0)._1 == SELF.tokens(0)._1` and `tokens(0)._2 >= byteArrayToLong(noteBytes.slice(32, 40))`
  - `propositionBytes == noteBytes.slice(40, noteBytes.size)`
  - `R4[Coll[Byte]].get == SELF.id` — **the lineage tag**
- output at `selfOutIdx`: the MM box, continuing, with script preserved, R5/R6/R8 preserved,
  `tokens(0)._1` preserved, `tokens(0)._2 == SELF.tokens(0)._2 - delivered`, and **R7 preserved exactly**
  (`refundPreserved`, the `basis.es` idiom — a fill must not cancel a refund the MM already announced)
- `selfOutIdx` box may be absent only if the collateral is fully consumed; the contract checks
  `selfOutIdx` output existence against `SELF.tokens(0)._2 - delivered == 0` (**open question Q3** — how
  to express "this output need not exist" without an `isDefined` check on a `Box`, which sigma 6's typer
  may reject)

No signature from the MM beyond the Schnorr on the note, and none from the recipient or attestors.

**PATH ANNOUNCE — MM signals intent to reclaim.** No collateral moves; R7 is set.
- `HEIGHT > SELF.R5[Long].get` — the fill window is already closed, so announcing can never shorten it.
  This is the constraint that makes the announcement safe; it is not in the draft and should be.
- `selfOut.R7[Long].get >= HEIGHT + COOL_OFF` — no backdating; `>=` tolerates delayed block inclusion
- script, R4, R5, R6, R8, tokens all preserved exactly (the AVL-free R5 problem does not arise here, but
  R5 holds a deadline that must not silently move)
- `SELF.R7[Long].getOrElse(0L) == 0L` — **one-shot**; re-announcing cannot reset the clock
- `proveDlog(decodePoint(SELF.R8[Coll[Byte]].get))`

**PATH RECLAIM — MM takes the collateral back.**
- `SELF.R7[Long].get > 0L` — a refund was announced
- `HEIGHT >= SELF.R7[Long].get` — the cooling-off period has elapsed
- `proveDlog(decodePoint(SELF.R8[Coll[Byte]].get))`

**On the 12-hour cooling-off period.** The draft's intent is preserved, but its security value should be
stated accurately rather than oversold. It is **not** an on-chain safety property: by the time ANNOUNCE
is reachable the fill window has already closed (R5), so no fill can be blocked by it. What it buys is
(a) an on-chain, publicly observable commitment that makes the MM's promise costly to break, and (b) a
window in which off-chain watchers — who monitor R7, as `basis.es` instructs wallets to do — can react to
a pending off-chain settlement before the MM's capital moves. That is an economic and social device, not a
consensus-enforced one. **If the owner decides 12h is not earning its complexity, the simplification is
available: drop ANNOUNCE and R7 entirely, and let RECLAIM fire on `HEIGHT > R5` alone.** That version has
one timer instead of two and one fewer path. Recorded as **open question Q6**; the spec keeps the
two-timer version because the draft asked for it.

### 5.6 The Schnorr check

Same construction as `vault-contract.md` §5 and `basis.es:335-346`, with the challenge binding the public
key (the strong Fiat-Shamir variant from ergoforum.org/t/3407):

```
a = decodePoint(noteSig.slice(0, 33))
z = byteArrayToBigInt(noteSig.slice(33, noteSig.size))
e = byteArrayToBigInt(blake2b256(noteSig.slice(0,33) ++ noteBytes ++ mmPubKey.getEncoded))
check: groupGenerator.exp(z) == a.multiply(mmPubKey.exp(e))      // z = r + e*x mod n
```

The signer must grind the nonce until `z` fits 254 bits, so its two's-complement interpretation via
`byteArrayToBigInt` is always positive (`MaxBigIntSizeInBytes` = 32, `vault-contract.md` §11). `basis.es`
uses 32-byte `z`; 33-byte `z` is the safer encoding and `MaxBigIntSizeInBytes` permits it, but the two must
agree exactly — recorded in the test matrix.

**A concrete typing hazard, unresolved.** `vault-contract.md` §4 records that `byteArrayToBigInt` only
typechecks when its argument is a *direct expression* — a bare `getVar(...).get`, a slice of one, or
`blake2b256(...)` thereof — and that **val references as arguments fail**. The snippet above passes
slices of vals (`noteSig.slice(...)`, `noteBytes.slice(...)`). `basis.es:336-346` does exactly this and is
deployed, so one of the two documents is wrong about the current typer. Two mitigations, both to be tried
at implementation time: write the slices inline in the argument position where cheap, and if the inline
form fights the typer, use slice-of-val and record the discrepancy against `vault-contract.md` §4.
**Open question Q7** — resolve by compiling, not by reading.

---

## 6. Case C — both legs off Ergo

The draft flags this as "hardest case ... maybe not required atm". The analysis says the draft is right,
and for a stronger reason than cost.

If neither leg lives on Ergo, the MM box has nothing to hold. The oracle service *can* attest both
foreign events — that is the one thing it is good at — but an attestation is a **fact, not an obligation**.
Nothing on Ergo is harmed when the MM walks away, so the box's spend conditions enforce nothing about
either leg.

What a case-C box could still do:

- record the agreed terms and the agreed attestor set, so both parties have a shared, hash-committed
  artifact;
- act as a **single consumption point** — one-shot, gated on dual attestation, so the two attestations are
  consumed together and cannot be replayed independently;
- serve as an RSN-bonded commitment, giving the attestor community a slashing hook.

None of those is user protection. Protection in case C has to come from the MM's foreign-chain collateral
and its reputation in the RSN community — i.e. from **governance and slashing, not from a script**. That
is a different product with a different trust model, and it should not be smuggled in under a contract
spec.

**Recommendation:** case C requires at least one leg to have an Ergo representation. Note that rsBTC, USE
and RSN all exist on Ergo, so most real pairs (rsBTC↔USE, rsBTC↔BNB) *do* qualify. The genuinely
excluded set is pairs with no Ergo-side asset at all (e.g. BNB↔ETH), which for v1 should be routed to an
existing bridge or refused. If a case-C commitment box is ever wanted, it is a small addition on top of §5
and should be specced separately.

---

## 7. Trust model

Stated plainly, in the style of `vault-contract.md` §9.

| Party | Trusted for | Not trusted for |
|---|---|---|
| **MM** | Nothing. Can reclaim only after `redeemDeadlineHeight` and an announced cooling-off period. | Cannot move collateral except to a fulfilling filler. Cannot cancel early. Cannot present a note twice. |
| **Filler** | Nothing. | Cannot double-fill (box is consumed; lineage tag). Cannot under-deliver (`amount` floor is a spend condition). Cannot forge an attestation (NFT singletons). |
| **Taker / recipient** | Nothing, but must still sign the tx — `proveDlog(recipient)` is a spend condition, so the recipient cannot be forced into a delivery they did not want. | — |
| **Attestor** | **Reporting facts about foreign chains.** This is the entire trust assumption, and it is real: a compromised attestor set can fabricate an `eventId` for an event that never happened. | Cannot move funds. Cannot present a note twice (NFT singleton, §3.3). Cannot change quorum. |
| **Attestor-set membership** | Eligibility is stake-gated on-chain (`RwtRepo`-style permits); quorum parameters are guard-gated (`RepoConfig`); the election of the guard set is off-chain governance (§3.5). | Cannot be changed without a new MM script — the script hash is pinned. |
| **Node / miner** | Nothing. Blocks are not censorship-resistant. | — |

**No custodian.** The MM's collateral is in a script-governed box and only the MM's key (for reclaim) or a
fulfilling fill (for delivery) can move it.

**The honest residual.** A compromised attestor quorum fabricates an `eventId`; a filler presents the
fabricated attestation against a genuine MM note; the MM's collateral is paid out for a foreign transfer
that never happened. The MM chose to trust that quorum when it accepted the note, which is why §3.1 uses
counting rather than averaging and why the quorum is a pinned, governed set rather than "whoever answers
first". This is the same shape as `vault-contract.md`'s phase-1 oracle trust, and the same mitigation
applies: attestor operator ≠ MM operator, per-deal size caps while centralised, and the phase-2 threshold
upgrade.

**Deliberate narrowing, stated as a choice.** `ergo-intents.md` §4 lists the miner as trusted for nothing
and claims no custodian. That safety is *earned by narrowness* — one offer, one filler, no pooled state —
and it is a choice, not a free consequence of the UTXO model. Rosen (`Collateral.es`, `Fraud.es`,
`Emission.es`, `Permit.es`, `X-AWC` — roughly 250 of its 587 script lines) buys its security with a
custodian plus a full staking and slashing apparatus. This design buys the same anti-double-spend property
as Rosen's quorum checks with ~40 lines and no slashing, because there is nothing pooled to protect. The
trade is that the moment this design grows shared or pooled state, it will need a fraction of Rosen's
apparatus. Recorded here so the choice is on the record rather than implied.

---

## 8. Market layer (out of contract scope)

From the draft: users do orders through a UX; after a round of off-chain exchange with market makers,
on-chain orders are created; there is a **separate MM-facing surface** in the form of API + MCP +
dashboard.

The auction mechanics are **NEAR Intents' protocol unchanged** — solvers compete on price over a WebSocket
JSON-RPC relay, taker accepts a quote, the winning filler broadcasts. `ergo-intents.md` §8 specifies this
and it applies verbatim here, with one adaptation that matters more in case B than in case A:

**A quote is only fillable while its MM box is unspent and `HEIGHT <= redeemDeadlineHeight`.** Case A has
the same race, but in case B the MM's *terms* depend on an oracle attestation that may not exist yet at
quote time, so a quote is really a promise about a future attestation. Fillers must re-check, at assembly
time: box unspent, fill window open, **and the aggregate attestation for the agreed `eventId` already
on-chain** (§3.4). The relay's `expirationTime` must be shorter than the residual fill window,
or the auction will routinely produce quotes that expire unfillable.

The MM-facing API surface (register a box, publish terms, watch attestations, request reclaim) is out of
scope for this document. It should be specced when there is a client.

---

## 9. Deferred: multiple notes per box (AVL)

One box per note is a real constraint on streaming liquidity: each fill is a box, so rent and the R5
deadline are per-fill. Collapsing N notes into one box requires the contract to remember which notes have
been spent, which needs per-note state — an **AVL tree in a register**, keyed by `eventId` (or by
`blake2b256(eventId ‖ amount ‖ recipient)` to bind the whole note), with an `insertOrUpdate` proof supplied
as a context variable.

`basis.es` is the working precedent: it keeps `hash(ownerKey ‖ receiverKey) -> (timestamp,
cumulativeRedeemed)` in R5, reads a lookup proof from context var 7, and requires
`nextTree == selfOut.R5[AvlTree].get`. Register pressure is the obstacle — R9 is the only free register
and the tree needs its own, so this would mean dropping `minAttestations` to a compile-time constant. The
MM script's coupling to `ATTEST_SCRIPT_HASH` (Q1) already means one deployment per attestor set, so a
constant threshold costs nothing that is not already spent.

This is **open question Q5**, and it is the one place where `ergo-intents.md`'s register budget (all six
used) is genuinely binding.

---

## 10. Constraints

Verified against `~/ergo/sigma-rust/ergotree-ir/src/serialization/op_code.rs` and
`~/ergo/sigmastate-interpreter/core/shared/src/main/scala/sigma/data/SigmaConstants.scala`.

| Constant | Value | Consequence here |
|---|---|---|
| `MaxRegisters` (id 4) | 10 | R0–R3 fixed; **6 free**. This box uses **all six** (R4–R8). R9 free. No room for the AVL tree (§9). |
| `MaxPropositionBytes` (id 5) | 4096 | Straight-line only. The k-commitment `filter`/`fold` lives in `Attestation.es`, not on the fill path; see Q8. |
| `MaxSigmaPropSizeInBytes` (id 8) | 1024 | Bounds the assembled sigma-prop proof. Two `proveDlog`s (MM on reclaim/announce, recipient on fill) is well inside it. |
| `MaxBoxSize` (id 1) | 4096 | R4 (32 B) + R8 (33 B) + two `Long`s + longs — trivially fine. |
| `MaxTokens` (id 3) | 255 | One collateral kind on the MM box; the aggregate is a separate box. |
| `MaxBigIntSizeInBytes` (id 7) | 32 | Bounds the Schnorr `z` encoding (§5.6). |
| `MaxTupleLength` (id 9) | 255 | Not binding. |

**Available and used:** `HEIGHT` (51), `INPUTS` (52), `OUTPUTS` (53), `SELF` (55), `filter` (69),
`exists` (62), `forall` (63), `sizeOf` (65), `byIndex` (66), `slice` (68), `blake2b256` (91),
`proveDlog` (93), `getVar` (115), `SigmaAnd` (122) / `SigmaOr` (123), `decodePoint` (126).

> **Correction to `ergo-intents.md` §10/Q2 and §11.** Both list the `Coll` combinators as opcodes 61–64
> (`map`/`exists`/`forall`/`fold`) but omit **`filter` (69)**. `filter` is the operator that actually
> makes an N-party quorum work in one straight-line script — `Commitment.es:53-74` and
> `EventTrigger.es:33-45` use it in production for exactly that. `map` is 61, `exists` 62, `forall` 63,
> `fold` 64, `sizeOf` 65, `byIndex` 66, `append` 67, `slice` 68, **`filter` 69**, `AVL_TREE` 70,
> `AVT_TREE_GET` 71. Also note `getVar[Long]` and `longToByteArray`/`byteArrayToLong` are used heavily by
> `basis.es` and are available.

**Not available:** Keccak-256 / SHA-3 (only `blake2b256`, 91, and `sha256`, 92) — so the canonical event
payload hash must be blake2b256-compatible; any chain event whose natural digest is Keccak (Ethereum logs)
needs a blake2b256 commitment computed by the attestor over its own re-encoding, which is an attestor-side
convention and **open question Q9**. No ECDSA, no Ed25519, no loops, no `distinct`, no `Option.isDefined`
on a `Box` (Q3).

**Toolchain:** sigma-state 6.0.6, `.es` sources compiled and tested from Kotlin, per
`vault-contract.md` §7 (`./gradlew :contracts:test`). `VersionContext.MaxSupportedScriptVersion` is 3.

---

## 11. Open questions

Ordered by blast radius. Each must be resolved by compiling and testing.

**Q1 — Is the compile-time `ATTEST_SCRIPT_HASH` pin acceptable?** After §3.4 dropped the pool-NFT pin, the
MM script's only coupling is to one `Attestation.es` deployment — **one MM script per attestation
instance**, the same trade `vault-contract.md` §8.3 makes with its oracle NFT. A runtime pin in R9 would
let one MM script serve several attestor sets, but R9 is also the only register left for the AVL tree of
§9. *Recommendation: keep the compile-time pin, and document the coupling as a deployment error rather
than a contract hole.*

**Q2 — Is `eventId`-only attestation binding sufficient?** §5.4 has the aggregate bind `eventId` and the
payload, while the MM's Schnorr binds `amount` and `recipient`. A hostile filler who holds a valid
attestation for a real event cannot redirect it, because the note fixes both fields — but prove it with
tests 2.7, 2.8 and 4.4 rather than by argument. The stronger alternative (attestors co-sign
`eventId ‖ amount ‖ recipient`, verified via `atLeast` over mapped `proveDlog`) binds everything at the
cost of requiring the attestor set online per fill and a key list in the MM box. **This is the single most
important question in the document**, because it decides whether the attestors are a *reporting service*
or a *co-signing service*.

**Q3 — Expressing an absent optional output.** When a fill consumes the collateral completely, the
continuing MM box at `selfOutIdx` need not exist. The natural form is an `isDefined` check on the `Box`,
which sigma 6's typer is unlikely to accept (boxes are not `Option`). Alternatives: require the continuing
output always (creating a dust box that must then be reclaimed), or require the filler to supply
`selfOutIdx` pointing at any output when the remainder is zero and check the token delta instead.
Measure, do not guess.

**Q4 — Recipient type.** v1 requires the note's `recipient` to be 33 B of `propositionBytes` (P2PK). P2SH,
multi-sig and contract recipients would need the note to carry a script digest and the contract to compare
`blake2b256(propositionBytes)` instead of raw bytes — cheap, but it changes the note format and the test
matrix. Note that `propositionBytes == SELF.propositionBytes` on the continuing box already establishes
script preservation, so the pattern is proven.

**Q5 — Multiple notes per box (AVL).** §9. Real constraint on register budget, and the main scaling limit.

**Q6 — Is the 12h cooling-off earning its place?** §5.5. If no, drop ANNOUNCE and R7 and reclaim on
`HEIGHT > R5`. Simpler by one path and one register. **Owner decision**, of the same kind as the
2026-09-18 fee removal recorded in `vault-contract.md` §6.

**Q7 — `byteArrayToBigInt` argument form.** §5.6. `vault-contract.md` §4 says val references fail;
`basis.es` ships code that does it. Resolve by compiling; record the answer against `vault-contract.md` §4
either way.

**Q8 — Aggregation cost.** The k-commitment `filter`/`fold` now lives in `Attestation.es`, not on the fill
path: with `k` up to the attestor count, does the aggregation transaction stay inside
`MaxPropositionBytes` (4096) and produce a `SigmaProp` under `MaxSigmaPropSizeInBytes` (1024)? Also, the
filter must not evaluate registers on boxes of other scripts, or the reducer will evaluate them anyway
(`vault-contract.md` §4, last bullet) — filter on `propositionBytes == ATTEST_SCRIPT_HASH` **first**, then
touch registers. Measure with the real k from the attestor set. The fill path itself now filters
`dataInputs` once — a handful of boxes, not k inputs — and cannot hit this limit.

**Q9 — Keccak chains.** §10. For an Ethereum-leg event, what exactly does the attestor hash? Options:
commit over the attestor's own re-encoding of the log (attestor-side convention, chain-agnostic), or hash
only the fields the MM contract cares about (txId ‖ blockHeight ‖ to ‖ amount). The second is simpler and
sufficient, since the contract never parses the payload.

**Q10 — Schnorr `z` encoding.** 32 or 33 bytes (§5.6). Must match the signer exactly; pick one and pin it
in the test vectors.

---

## 12. Test matrix

Staged. **Stage 0** must be green before §5 is written, because stage 0 tests the typing assumptions the
whole design rests on.

**Stage 0 — typing assumptions (§5.6, Q7, Q10)**
0.1. `byteArrayToBigInt` on a slice of a val reference — compiles and evaluates. (Resolves Q7. If it
     fails, rewrite inline and re-run 0.1 as the inline form.)
0.2. `byteArrayToLong` on a slice of a val reference.
0.3. `byteArrayToLong` on a val holding an `AvlTree.get` result.
0.4. Schnorr over the note verifies under 32-byte `z` and under 33-byte `z`; both agree with the signer.
0.5. `z` with the sign bit set — rejected.
0.6. `z` = group order `n` as 32 bytes — rejected.
0.7. A 33-byte `a` that is not a valid curve point — `decodePoint` throws during evaluation, spend
     rejected.
0.8. Honest `(a, z)` with one flipped bit in the carried `noteBytes` — rejected (challenge recomputes over
     var bytes).

**Stage 1 — attestation contracts (§3.3)**
1.1. Attestor posts a commitment for `eventId`, carrying its NFT — passes.
1.2. Commitment missing the attestor NFT — fails.
1.3. Commitment carrying another attestor's NFT — fails.
1.4. Commitment older than the freshness bound in R6 — fails (record the bound chosen).
1.5. Two commitments bearing the same NFT in one transaction — fails (NFT amount 1; the distinctness
     property of §3.3, explicitly tested).
1.6. Aggregate built from fewer than `MIN_ATTESTATIONS` commitments — fails.
1.7. Aggregate whose `R7` does not equal the number of commitment inputs — fails.
1.8. Aggregate whose `R5` differs from a commitment's `R4` — fails.
1.9. Aggregate whose payload does not match a commitment's `R5` digest — fails.
1.10. Aggregate spend that changes `R4`/`R5`/`R6`/`R7` — fails (replication is the only path).
1.11. Commitment redeemed by the attestor before any aggregate forms — passes; NFT returned to a permit.

**Stage 2 — fill path (§5.5)**
2.1. Fill with a valid MM signature, an aggregate with `R7 >= k`, deadline open, exact `amount` — passes;
     lineage-tagged delivery output created; collateral conserved.
2.2. Fill with `amount` **below** the note's — fails.
2.3. Fill with `tokens(0)._1` != the MM box's collateral id — fails.
2.4. Fill to an output whose `R4 != SELF.id` — fails.
2.5. Fill to an output whose `propositionBytes` != the note's `recipient` — fails.
2.6. Fill with an MM signature from a key other than R8 — fails.
2.7. Fill whose note `eventId` differs from the aggregate's `R5` — fails.
2.8. Fill against an aggregate whose `R7` is `k - 1` — fails. **This is the quorum test; it and 2.7
     together are the specification of §3.**
2.9. A data input with the right registers but `propositionBytes != ATTEST_SCRIPT_HASH` — fails.
2.10. An aggregate for a different event (other chain, amount or recipient) presented against this note —
     fails, because `eventId` is recomputed over the canonical payload.
2.11. Fill with `HEIGHT > redeemDeadlineHeight` — fails **in the fill branch**, not rerouted to reclaim
      (`vault-contract.md` §3.3 regression).
2.12. Fill with the continuing box's R7 altered (cancelling a pending refund) — fails.
2.13. Partial fill (collateral remains) — passes; continuing box carries the exact remainder.
2.14. Full fill (collateral exhausted, no continuing box) — passes or fails per **Q3**; the test records
      whichever the implementation settles on and is marked `@Disabled` until Q3 is answered.
2.15. Fill with no aggregate data input — fails.
2.16. Fill with two matching aggregate data inputs — fails (exactly one is required, §3.4).

**Stage 3 — refund paths**
3.1. Announce with `HEIGHT <= redeemDeadlineHeight` — fails (cannot shorten the fill window).
3.2. Announce with R7 set into the past — fails (no backdating).
3.3. Re-announce when R7 is already set — fails (one-shot; cannot reset the clock).
3.4. Reclaim before `R7` — fails.
3.5. Reclaim at/after `R7` with the MM key — passes; all collateral to an MM-chosen address.
3.6. Reclaim with the wrong key — fails.
3.7. Announce and reclaim in the same transaction — **must fail**; otherwise the cooling-off period is
      bypassable in one tx. This is the test that proves §5.5's two-path split is real.
3.8. Reclaim tx supplying context variables (var 0 mis-supplied) — behaviour recorded; must not silently
      route into fill.

**Stage 4 — cross-property**
4.1. Fill racing the deadline: `HEIGHT == redeemDeadlineHeight` — passes (window is inclusive).
4.2. Two fills of the same box in one transaction — fails (R7/… self-index collision; see below).
4.3. Aggregate reused across two different MM notes for the same event — passes if the event genuinely
      occurred once and both notes are distinct claims on it; **the behaviour must be recorded and
      consciously accepted or forbidden**, because it is a double-claim surface that the NFT does *not*
      close (the NFT closes double-*attestation*, not double-*claim*). Flagged as a design question for
      the owner.
4.4. MM note signed for event `E1`, presented against an aggregate for event `E2` — fails.
4.5. Filler supplies `fillOutIdx` pointing at a nonexistent output index — fails.

---

## 13. Sources

- `~/ergo/p2pgate/specs/vault-contract.md` — §3.2 (raw-`Coll[Byte]` key storage), §3.3 (path-selection
  discipline and the post-timeout regression), §4 (sigma-6 typing constraints), §5 (in-script Schnorr,
  freshness binding), §6 (2026-09-18 fee removal), §7 (test-matrix style), §8.3 (compile-time NFT pin and
  its deployment-coupling semantic), §8.4, §9 (honest trust-model statements).
- `~/ergo/p2pgate/onramp-insurance.md` — §2 (mixer-derived reclaims; relevant to §13 note below), §3.3
  (Keccak absence), §5.
- `~/ergo/intents/ergo-intents.md` — §3 (lineage tag, divergences from `sigma.tex`), §4 (trust model),
  §5 (same-chain box), §8 (market layer), §9 (non-goals this document revises), §10 (open questions),
  §11 (constraint table, corrected here), §12 (test-matrix style).
- `~/ergo/oracle-core` — **2.0** on `develop` (v2.0.6, HEAD `d38bc44`): `core/src/contracts/refresh.rs`,
  `core/src/contracts/pool.rs`, `core/src/box_kind/oracle_box.rs`, `core/src/box_kind/pool_box.rs`,
  `core/src/default_parameters.rs` (embedded contract bytes, "Tracks values described in EIP-0023").
  **1.0** on upstream `master` (the local clone is `develop`-only): `smart-contracts/v0.2/data_point.es`,
  `live_epoch.es`, `epoch_prep.es` (`data_point.es` enforces the `R6 > 0` positivity rule; `live_epoch.es`
  is the 1.0 averaging rule).
- **EIP-0023 is an unmerged draft.** There is no `eip-0023.md` on `ergoplatform/eips@master`; it exists
  only on branch `eip23` as `eip-0023/eip-0023.md` plus
  `eip-0023/contracts/{pool,oracle,refresh,ballot,update}_contract.es`. Cite it as a draft, not a
  standard.
- `~/ergo/rosen/contract` (`dev`, tag `7.1.1-4302d8d`) — `Lock.es` and `GuardSign.es` (the `atLeast`
  over mapped `proveDlog` threshold and the data-input guard box, i.e. `vault-contract.md`'s phase-2
  target); `Commitment.es:53-74` (permissionless aggregation) and `EventTrigger.es:33-45` (aggregate box,
  payload in `R5`, count in `R7`); `Collateral.es:13,30-36` (delta arithmetic and the zero-token
  defensive form, relevant to Q3); `RwtRepo.es` (stake-gated permits), `RepoConfig.es` (guard-gated
  quorum parameters), `Fraud.es`, `Emission.es`.
- `~/ergo/rosen/watcher` (`dev`, v6.3.2) — `src/ergo/boxes.ts:createTriggerEvent` (the twelve-field
  payload layout, amounts as 8-byte big-endian via `ArrayBuffer(8)`, addresses as UTF-8 strings);
  `src/transactions/commitmentReveal.ts` (permissionless trigger creation); `src/utils/interfaces.ts`
  (`Observation`); `package.json` (chain-specific bridge observation extractors).
- `~/ergo/basis-tracker` — `contract/basis.es` and `contract/basis-token.es`: in-script Schnorr with
  strong Fiat-Shamir (`basis.es:335-346`), AVL-tree redemption state and `insertOrUpdate` proof checking
  (§9 precedent), the two-phase refund with `refundPreserved` on the redemption path
  (`basis.es:360`), the `getVar`-packed action/index idiom (`basis.es:213-215`), and the security
  analysis framing in the contract header.
- `~/ergo/chaincash` — `contracts/onchain/note.es`, `reserve.es` (lineage/history tagging, multi-path
  contracts).
- `kii-dot/rosen-port` — the custodial batch-bridge counter-example discussed in §4: pooled balance,
  DB-as-ledger, TOCTOU double-bridge race.
- `~/ergo/sigma-rust/ergotree-ir/src/serialization/op_code.rs` — opcode inventory, including `filter` (69),
  omitted from `ergo-intents.md` §10/§11.
- `~/ergo/sigmastate-interpreter/core/shared/src/main/scala/sigma/data/SigmaConstants.scala` — all size
  limits in §10.
- `~/ergo/sigmastate-interpreter/core/shared/src/main/scala/sigma/VersionContext.scala` — script version 3.
- `docs/wpaper/sigma.tex` — §"Example: atomic exchange on a single block chain" (331–360), lineage-tag
  attack (line 348), token-conservation rule (line 319).
- ergoforum.org/t/3407 — verifying Schnorr signatures in ErgoScript.

**Open cross-reference, not resolved here:** `onramp-insurance.md` §2 proposes reclaiming through
mixer outputs / stealth addresses so routine reclaims do not link a maker's boxes. The same question
applies to the MM's RECLAIM path (§5.5) and `ergo-intents.md` §10/Q7 asks it for the maker. The answer is
the same in both cases and is not yet written down: the payee is unconstrained on every path, so a
mixer-derived address is a **wallet-side convention, not a contract property** — the contract cannot
enforce it and does not need to. Recorded here so it is not asked twice.

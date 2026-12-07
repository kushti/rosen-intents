# Rosen Intents — EIP-0006 On-chain Contract Specification (v1)

**Status:** draft for ErgoScript implementation; no contract here has been compiled or costed.
**Companion to:** `seed/rosen-intents-draft-2.md`.
**Format:** [EIP-0006](https://github.com/ergoplatform/eips/blob/master/eip-0006.md).

This specification covers the Ergo contracts, not foreign-chain observation, UI negotiation, or pool selection. V1 uses signed `payoutAmount`, commitment-height timers, optional UI fees, direct quorum attestations for optimistic settlement, and voting dispute boxes as fallback. Foreign payment facts remain oracle attestations, not ErgoScript proofs.

## Contents

1. [Conventions](#1-conventions)
2. [Deal terms and evidence](#2-deal-terms-and-evidence)
3. [Shared timing, fees, and trees](#3-shared-timing-fees-and-trees)
4. [Vault](#4-vault)
5. [Deal](#5-deal)
6. [Pool tracker](#6-pool-tracker)
7. [Operator permit](#7-operator-permit)
8. [Dispute](#8-dispute)
9. [Invariants and implementation notes](#9-invariants-and-implementation-notes)

## 1. Conventions

- All hashes are Ergo `blake2b256`. Token, asset, vault, pool, deal, origin-box, event, and recipient identifiers are 32 bytes unless stated otherwise.
- `recipientHash = blake2b256(propositionBytes)`. A payout output carries actual `propositionBytes` of length `1..1024`; the contract compares its hash.
- External addresses are `1..256` bytes of UTF-8 text in the chain registry's standard format for that address type. Binary addresses use the registry's text encoding.
- Numeric encodings `i8`, `i16`, `i32`, and `i64` are signed big-endian two's-complement values corresponding to `Byte`, `Short`, `Int`, and `Long`. `bytes(n)` is an `i16` length followed by `n` bytes. Lengths, heights, indices, nonces, timestamps, and chain ids are non-negative; amounts are positive unless explicitly optional. Intermediate arithmetic uses signed 256-bit `BigInt` where needed.
- `ZERO_32` means 32 zero bytes. `A` means `payoutAmount`, `V` the vault's collateral balance, and `O` its outstanding amount.
- Every input has its own context extension. Var 0 is `action * 10 + selfOutputIndex`, where the output index is `0..9` and zero for a destroyed box. Additional variables are named in the actions. Unknown actions fail.
- Every named authenticated input or data-input is unique. Filters check script/token identity before reading registers. Output indices must exist. Builder inputs, change, and miner-fee outputs are otherwise unconstrained.
- Template hashes `DEAL_SCRIPT_HASH`, `TRACKER_SCRIPT_HASH`, `PERMIT_SCRIPT_HASH`, and `DISPUTE_SCRIPT_HASH` are deployment constants. Pool ids live in boxes so pool templates are shared. Vault/deal authentication uses the vault NFT, the deal token at vault `tokens(2)`, and `DEAL_SCRIPT_HASH`; no cyclic vault/deal hash constant is used.

Common constants:

| Constant | Value | Constant | Value |
|---|---:|---|---:|
| `OPERATOR_COUNT` | 16 | `QUORUM` | 9 |
| `INITIAL_DISPUTE_TOKENS` | 100,000,000 | `INITIAL_OPERATOR_TOKENS` | 16 |
| `OPERATOR_RSN_STAKE` | 50,000 raw RSN units | `OPERATOR_ERG_STAKE` | 500,000,000,000 nanoERG |
| `MIN_PAYOUT_AMOUNT` | 10,000 raw units | `BLOCKS_PER_HOUR` | 30 |
| `ATTESTATION_MAX_AGE` | 30 blocks | `FEE_DENOMINATOR` | 10,000 |

`VAULT_MIN_NANOERG`, `DEAL_MIN_NANOERG`, `DISPUTE_MIN_NANOERG`, `PERMIT_MIN_NANOERG`, and `FEE_OUTPUT_NANOERG` are deployment values sufficient for current minimum-box rules. `SETTLEMENT_RESERVE = 5 * FEE_OUTPUT_NANOERG`. `maxDisputeNanoErg >= 2 * DISPUTE_MIN_NANOERG`. Separate builder inputs pay miner fees.

## 2. Deal terms and evidence

### 2.1 Canonical terms

`encodedDealTerms` is the concatenation of these fields without padding or trailing bytes:

| # | Field | Encoding | # | Field | Encoding |
|---:|---|---|---:|---|---|
| 0 | `version` | `i8 = 1` | 10 | `destinationAsset` | 32 bytes |
| 1 | `vaultId` | 32 bytes | 11 | `receivingAddress` | `bytes(1..256)` |
| 2 | `nonce` | `i64` | 12 | `minimumReceiveAmount` | `i64` |
| 3 | `sourceChain` | `i32` | 13 | `signedAt` | `i64` Unix seconds, informational |
| 4 | `sourceAsset` | 32 bytes | 14 | `sourcePoolId` | 32 bytes |
| 5 | `sourceAddress` | `bytes(1..256)` | 15 | `destinationPoolId` | 32 bytes |
| 6 | `serviceDepositAddress` | `bytes(1..256)` | 16 | `payoutAmount` | `i64` collateral units |
| 7 | `backupRecipientHash` | 32 bytes | 17 | `maxDisputeNanoErg` | `i64` |
| 8 | `sourceAmount` | `i64` | 18 | `uiRecipientHash` | 32 bytes |
| 9 | `destinationChain` | `i32` | 19 | `uiFeeBps` | `i16`, `0..5` |

`dealId = blake2b256(ASCII("ROSEN_INTENTS_DEAL_V1") || encodedDealTerms)`.

Decoders reject non-canonical lengths, trailing bytes, negative values, zero amounts, invalid ranges, `A < MIN_PAYOUT_AMOUNT`, and excessive dispute ERG. `uiFeeBps == 0` requires `uiRecipientHash == ZERO_32` and creates no UI output; otherwise the hash must be non-zero. The attestation pool id comes from the vault.

`payoutAmount` is the signed collateral amount reserved and used for payout and fee calculations. It is not implicitly `sourceAmount` or `minimumReceiveAmount`; the user accepts the amount as part of the signed terms.

### 2.2 Schnorr signatures and stamps

A signature is 65 bytes: compressed nonce point `R` (33 bytes) and scalar `z` (32-byte big-endian), with `z` below the secp256k1 order and encoded as a non-negative `byteArrayToBigInt`. Signers grind until sigma-state accepts the encoding. For key `P` and order `q`:

```text
e = blake2b256(R || signedMessage || compressed(P)) mod q
verify g^z = R * P^e
```

Use the repository's strong Fiat–Shamir ErgoScript pattern. The service signs `ASCII("ROSEN_INTENTS_SERVICE_V1") || encodedDealTerms` with vault R4.

A quorum stamp is exactly nine operator indices and nine signatures. Indices are strictly increasing `Byte` values `0..15`, and each signature uses the corresponding key in the payment/attestation tracker's R4. Duplicate or reordered indices fail.

- Pre-deal attestation signs `ASCII("ROSEN_INTENTS_ATTEST_V1") || dealId`.
- A direct payment attestation signs `ASCII("ROSEN_INTENTS_PAYMENT_V1") || dealId || reportKind || eventDigest || i64(reportHeight)`. `reportKind` is one byte: 0 source, 1 destination.

The pre-deal stamp attests readiness and nonce uniqueness off-chain. Equivocation is two different signed deal terms for one vault/nonce, with at least one stamped.

### 2.3 Payment reports

Every `eventDigest` commits off-chain to `dealId`, foreign transaction id, payer, recipient, asset, amount, and foreign inclusion height. A source event must satisfy the user-payment deadline; a destination event must satisfy the deal's service deadline. These foreign-chain checks are oracle duties.

A payment report has one of two equivalent forms. In either form, the tracker is formed and its pool NFT matches the relevant deal role.

| Form | Authentication | `reportHeight` and digest |
|---|---|---|
| Direct | Source/destination tracker data-input plus a valid direct payment stamp | Signed fields; require `reportHeight >= H0` and `0 <= HEIGHT - reportHeight <= ATTESTATION_MAX_AGE` |
| Dispute | Tracker data-input plus a finalized `PAID` dispute with `DISPUTE_SCRIPT_HASH` and matching pool, token, deal, origin-box id, and report kind | `dispute.finalHeight` and `dispute.R9`; no age limit |

For a dispute report, the context-supplied digest and height must equal R9 and finalHeight. A `PENDING` or `NOT_PAID` box is not a positive payment report. A `NOT_PAID` result used for timeout resolution is authenticated by the same script, pool, token, deal, origin-box, and report-kind checks. Direct reports avoid creating dispute boxes in the optimistic case.

## 3. Shared timing, fees, and trees

### 3.1 Timing

All deadlines use Ergo heights; `signedAt` and foreign timestamps do not drive transitions. “After X” means `HEIGHT > X`.

| Constant | Blocks | Meaning |
|---|---:|---|
| `USER_PAYMENT_DEADLINE` | 180 | Six-hour source-event policy enforced by oracles |
| `DISPUTE_OPEN_EARLIEST` | 120 | Source dispute opens at `H0+120` |
| `DISPUTE_OPEN_LATEST` | 360 | Last source-dispute height and earliest no-deal resolution boundary |
| `SERVICE_PAYMENT_EXTENSION` | 180 | Service deadline is source `reportHeight + 180` |
| `VOTING_PERIOD` | 180 | Dispute voting duration |
| `WITHDRAWAL_COMMIT_GRACE` | 720 | One day of commitments after announcement |
| `WITHDRAWAL_DELAY` | 5,040 | One week before final withdrawal |
| `DISPUTE_CLEANUP_DELAY` | 21,600 | Thirty days before report cleanup |
| `DISPUTE_BURN_DELAY` | 788,400 | Three 365-day years before token burn |

A source dispute opens in `ACTIVE` while `H0+120 <= HEIGHT <= H0+360`. A destination dispute opens in `USER_PAID` while `HEIGHT <= serviceDeadline`. No-deal merge requires `HEIGHT > H0+360` and, if a source dispute exists, its finalized `NOT_PAID` result. User payout requires `HEIGHT > serviceDeadline` and, if a destination dispute exists, its finalized `NOT_PAID` result.

### 3.2 Fees

`fee(A,b) = floor(A*b/10000)`, computed without overflow and rounded independently per output.

```text
uiSuccess  = fee(A, uiFeeBps)
uiDispute = fee(A, 2 * uiFeeBps)
successFee = 3 * fee(A,5) + uiSuccess
disputeFee = 2 * fee(A,20) + fee(A,5) + uiDispute
```

| Outcome | Source pool | Destination pool | Attestation pool | UI | Collateral result |
|---|---:|---:|---:|---:|---|
| Service-favored success | 5 bps | 5 bps | 5 bps | `uiFeeBps` | Vault receives `A-successFee` |
| User payout | 20 bps | 20 bps | 5 bps | `2*uiFeeBps` | Backup receives `A-disputeFee`; vault receives 0 |
| No deal | 0 | 0 | 0 | 0 | Vault receives `A` |

Default UI behavior uses `uiFeeBps = 5`, preserving 20-bps success and 55-bps dispute totals before rounding. Alternative UIs may use zero. Pool output hashes come from tracker R7; UI and backup hashes come from the signed terms. Each fee/backup output carries exactly `FEE_OUTPUT_NANOERG`, funded by the deal's settlement reserve. Reusing a pool in several roles does not merge its role fees.

### 3.3 Authenticated trees

AVL keys are never deleted. Vault deal keys are append-only but their status byte is mutable (`insertAllowed = updateAllowed = true`, `removeAllowed = false`). Pool dispute entries are insert-only (`updateAllowed = removeAllowed = false`).

| Tree | Key | Value | Transition |
|---|---|---|---|
| Vault deals | `nonce` (`i64`, 8 bytes) | `dealId || status`, where status 0 is `ACTIVE`, 1 is `CLOSED` | Insert on commit; update only `ACTIVE -> CLOSED` on final merge |
| Pool disputes | `vaultId || nonce` (40 bytes) | `originDealBoxId` | Insert on first dispute; lookup again when one pool serves both payment roles |

Sequential nonces make a separate deal-id uniqueness tree unnecessary because `dealId` commits to vault id and nonce.

## 4. Vault

### 4.1 Layout and states

A vault reserves collateral and deal tokens in child deal boxes. `backing = V + O`; every non-terminal vault has `V > 0`, equivalently `0 <= O < backing`. Only V7 may drain the vault.

| Field | Content |
|---|---|
| Tokens | `tokens(0)` vault NFT, amount 1; `tokens(1)` collateral, `V > 0`; `tokens(2)` deal token, `MAX_DEALS-activeDealCount > 0`. Ids are read from these fixed positions. |
| R4 | `GroupElement`, service owner key |
| R5 | `AvlTree`, deals tree |
| R6 | `Long`, `lastNonce`, initially -1 |
| R7 | `Long`, withdrawal announcement height, 0 if none |
| R8 | `Coll[Long]`, `[outstanding, flags]`; flag bit 0 is `FROZEN`, other bits invalid |
| R9 | `Coll[Byte]`, attestation pool NFT id |
| Constants | `vaultId`, `MAX_DEALS >= 2`, `DEAL_SCRIPT_HASH`, `TRACKER_SCRIPT_HASH`, minimum ERG values, timing constants |

States are `OPERATING` (not frozen, R7=0), `WITHDRAWAL_GRACE` (R7>0, `HEIGHT<=R7+720`), `WITHDRAWAL_WAIT` (grace expired), `FROZEN` (flag set; R7 timers still apply), and terminal `WITHDRAWN`. Every recreation preserves all fields except the changes named below and keeps all three token entries positive.

### 4.2 Actions

**V0 Commit — OPERATING/WITHDRAWAL_GRACE → same.**
Data-inputs: source, destination, and attestation trackers, all formed and authenticated. Inputs: one vault. Outputs: recreated vault and deal.
Conditions: valid terms with `nonce = R6.lastNonce+1`; valid service signature and pre-deal stamp; deals-tree insert `nonce -> dealId||ACTIVE`; `A < V`, `O+A < backing`, `SELF.tokens(2)._2 > 1`; sufficient vault ERG. Vault output loses `A` collateral at `tokens(1)`, one deal token at `tokens(2)`, and `DEAL_MIN_NANOERG+maxDisputeNanoErg+SETTLEMENT_RESERVE` ERG, leaving at least `VAULT_MIN_NANOERG`; R6 increments and R8 outstanding adds `A`. The deal output satisfies §5.1. Vars: 1 terms, 2 service signature, 3 indices, 4 signatures, 5 insert proof, 7 deal output index.

**V1 Top up — OPERATING or FROZEN with R7=0 → same.**
Data-inputs: none. Inputs: vault. Outputs: recreated vault.
Conditions: collateral/ERG do not decrease, at least collateral increases or ERG grows by `MIN_TOPUP_NANOERG`, and every register and token id/position is preserved. No signature. Announced vaults cannot top up.

**V2/V3/V4 Final merge — any non-terminal state → same; corresponding deal is terminal.**
Data-inputs: those required by D2/D3/D4. Inputs: vault and exactly one authenticated deal. Outputs: recreated vault plus settlement outputs required by the deal action.
Conditions: the deal token returns at `tokens(2)`; R5 updates `dealId||ACTIVE -> dealId||CLOSED`; outstanding decreases by exactly `A`; positive collateral and deal-token entries remain. Var 1 is the deals-tree update proof. No owner signature is required.

| Vault action | Deal action | Vault collateral increase | Vault ERG increase |
|---|---|---:|---:|
| V2 no deal | D2 | `A` | `deal.value` |
| V3 service success | D3 | `A-successFee` | `deal.value-(3+uiOutputCount)*FEE_OUTPUT_NANOERG` |
| V4 user payout | D4 | 0 | `deal.value-(4+uiOutputCount)*FEE_OUTPUT_NANOERG` |

`uiOutputCount` is 0 when `uiFeeBps=0`, otherwise 1. V2/V3 increase positive collateral; V4 preserves it.

**V5 Freeze — any non-frozen state → FROZEN.**
Data-inputs: formed attestation tracker identified by R9. Inputs: vault. Outputs: identical vault except flags.
Conditions: two canonically encoded messages for this vault and the same nonce have different deal ids, both service signatures verify, and one has a valid pre-deal stamp. V0 is forbidden afterward; merges and withdrawal continue, and V1 follows its normal R7 guard. Only already committed deals are resolved after freezing; v1 has no recovery commitment for an uncommitted evidence message. Vars: 2 signature A, 3 indices, 4 signatures, 8 terms A, 9 terms B, 10 signature B.

**V6 Announce withdrawal — unannounced state → WITHDRAWAL_GRACE (or FROZEN with R7 set).**
Data-inputs: none. Inputs: vault. Outputs: identical vault except R7.
Conditions: old R7=0, new R7>=HEIGHT, and `proveDlog(R4)`. R7 cannot later be cleared or moved.

**V7 Complete withdrawal — announced state → WITHDRAWN.**
Data-inputs: none. Inputs: vault. Outputs: owner-selected.
Conditions: `HEIGHT > R7+WITHDRAWAL_DELAY`, outstanding=0, all `MAX_DEALS` deal tokens are present, and `proveDlog(R4)`. The vault and its tokens may be drained.

## 5. Deal

### 5.1 Layout and states

| Field | Content |
|---|---|
| Tokens | `tokens(0)` deal token from vault `tokens(2)`, amount 1; `tokens(1)` collateral from vault `tokens(1)`, amount `A>0` |
| R4 | `Coll[Byte]`, `dealId` |
| R5 | `Coll[Byte]`, `backupRecipientHash` |
| R6 | `Coll[Coll[Byte]]`, `[vaultId, sourcePoolId, destinationPoolId, attestationPoolId, uiRecipientHash]` |
| R7 | `Coll[Long]`, `[nonce, payoutAmount, commitHeight, stateCode, serviceDeadline, maxDisputeNanoErg, disputeFlags]` |
| R8 | `Coll[Byte]`, empty before first dispute, then `originDealBoxId` |
| Constants | `vaultId`, `TRACKER_SCRIPT_HASH`, `DISPUTE_SCRIPT_HASH`, minimum ERG values, timing/fee constants |

States are `ACTIVE` (code 0, serviceDeadline=0) and `USER_PAID` (code 1, serviceDeadline set by the source report). Terminal states are `MERGED_NO_DEAL`, `MERGED_SERVICE`, and `MERGED_USER`, none of which leaves a deal box. Flag bit 0 records a source dispute and bit 1 a destination dispute. The first dispute sets R8 to the input `SELF.id`; later actions preserve it. All recreations preserve everything except state, serviceDeadline, flags, first-origin assignment, and ERG spent on dispute creation.

### 5.2 Actions

**D0 Apply source report — ACTIVE → USER_PAID.**
Data-inputs: source tracker and the direct or dispute report selected by var 1. Inputs: deal. Outputs: recreated deal.
Conditions: authenticate a kind-0 report under §2.3 and set `serviceDeadline = reportHeight+SERVICE_PAYMENT_EXTENSION`; all funds, terms, origin id, and flags are preserved. Vars: 1 report form (0 direct, 1 dispute), 2 eventDigest, 3 reportHeight, 4 indices, 5 signatures (direct form only).

**D1 Open dispute — ACTIVE or USER_PAID → same; executes with T1.**
Data-inputs: vault, authenticating the deal token at `tokens(2)`. Inputs: deal and selected pool tracker. Outputs: recreated deal, tracker, and dispute.
Conditions: kind 0 requires `ACTIVE`, no source flag, and `H0+120 <= HEIGHT <= H0+360`; kind 1 requires `USER_PAID`, no destination flag, and `HEIGHT<=serviceDeadline`. Set the flag and first origin id, move exactly `DISPUTE_MIN_NANOERG` from deal to dispute, preserve collateral/state/deadline, and create the initial dispute in §8.1. Deal var 1 is report kind.

**D2 No-deal merge — ACTIVE → MERGED_NO_DEAL; executes with V2.**
Data-inputs: if the source flag is set, source tracker and finalized source `NOT_PAID` dispute; otherwise none. Inputs: deal and vault. Outputs: recreated vault.
Conditions: `HEIGHT > H0+360` and any open source dispute is finalized `NOT_PAID`. All collateral and deal ERG return to the vault; no fees are paid. Var 1 selects the vault output.

**D3 Service-favored merge — USER_PAID → MERGED_SERVICE; executes with V3.**
Data-inputs: source, destination, and attestation trackers, plus a direct or dispute destination report. Inputs: deal and vault. Outputs: recreated vault, three pool-fee outputs, and an optional UI output.
Conditions: authenticate a kind-1 report under §2.3. Pay `fee(A,5)` to each pool and `uiSuccess` to UI when enabled, using the recipients and output ERG rules in §3.2. Vault receives `A-successFee` collateral and the remaining deal ERG. Vars: 1 report form, 2 eventDigest, 3 reportHeight, 4 indices, 5 signatures (direct only), 6 vault output, 7 source fee, 8 destination fee, 9 attestation fee, 10 UI output index (ignored when disabled).

**D4 User payout — USER_PAID → MERGED_USER; executes with V4.**
Data-inputs: source, destination, and attestation trackers; if the destination flag is set, also its finalized `NOT_PAID` dispute. Inputs: deal and vault. Outputs: recreated vault, three pool-fee outputs, optional UI output, and backup output.
Conditions: `HEIGHT > serviceDeadline`; any open destination dispute is finalized `NOT_PAID`. Pay `fee(A,20)` to each payment pool, `fee(A,5)` to attestation, and `uiDispute` to UI when enabled. Backup receives `A-disputeFee` collateral and proposition bytes whose hash is R5. Every fee/backup output carries exactly `FEE_OUTPUT_NANOERG`; remaining deal ERG returns to the vault. Vars: 1 vault output, 2 source fee, 3 destination fee, 4 attestation fee, 5 UI output (ignored when disabled), 6 backup output.

## 6. Pool tracker

### 6.1 Layout and states

| Field | Content |
|---|---|
| Tokens | Pool NFT, amount 1; dispute token, initially 100,000,000; operator token, initially 16. Their ids are in R9 |
| R4 | `Coll[Coll[Byte]]`, 16 slots, each empty or a 33-byte operator key |
| R5 | `AvlTree`, pool dispute tree |
| R6 | `Coll[Long]`, `[formedCount, quorum=9, votingPeriod=180, operatorRsnStake, operatorErgStake]` |
| R7 | `Coll[Byte]`, 32-byte pool fee recipient hash |
| R8 | `Coll[Byte]`, RSN token id |
| R9 | `Coll[Coll[Byte]]`, `[operatorTokenId, disputeTokenId]` |
| Constants | `PERMIT_SCRIPT_HASH`, `DISPUTE_SCRIPT_HASH`, minimum ERG values, stake/timing constants |

States are `FORMING` (`0<=formedCount<16`) and `FORMED` (`formedCount=16`). R7–R9, quorum, voting period, and stake parameters never change. R4 changes only through T0/T3, R5 through T1, and token balances through the actions below. The tracker has no teardown path.

### 6.2 Actions

**T0 Admit operator — FORMING → FORMING or FORMED.**
Data-inputs: none. Inputs: tracker and permit funding. Outputs: recreated tracker and operator permit.
Conditions: var 1 selects an empty key slot; var 2 supplies a new unique key; every existing operator and the new key signs; R4 and formedCount update; one operator token and exactly `OPERATOR_RSN_STAKE` RSN plus `PERMIT_MIN_NANOERG+OPERATOR_ERG_STAKE` nanoERG move into the permit. Var 3 selects the permit output. Admission at count 16 is impossible.

**T1 Create dispute — FORMED → FORMED; executes with D1.**
Data-inputs: vault whose `tokens(2)._1` equals the deal's `tokens(0)._1`. Inputs: tracker and deal. Outputs: recreated tracker, deal, and dispute.
Conditions: report kind matches the pool role; an authenticated insert adds `(vaultId,nonce)->originDealBoxId`, or a lookup returns the same entry when this pool serves both roles; one dispute token moves to a correctly initialized dispute containing `DISPUTE_MIN_NANOERG`. Deal flags allow at most one dispute per role. Vars: 1 AVL proof, 2 dispute output, 3 report kind, 4 tree mode (0 insert, 1 lookup).

**T2 Cleanup dispute — FORMED → FORMED; executes with R3.**
Data-inputs: vault named in dispute R5. Inputs: tracker and finalized dispute. Outputs: recreated tracker.
Conditions: `HEIGHT > createdHeight+DISPUTE_CLEANUP_DELAY`; the dispute's pool id and dispute-token id match this tracker; var 2 is a vault R5 lookup proving `dealId||CLOSED`; dispute token and ERG return to the tracker; other state is preserved. If the vault was destroyed, cleanup is unavailable and R4 remains the only disposal path.

**T3 Operator exit — FORMING → FORMING; executes with P1.**
Data-inputs: none. Inputs: tracker and permit at var 1. Outputs: recreated tracker and owner collateral output at var 3.
Conditions: leaving owner and every other current operator sign; the key slot clears, formedCount decreases, operator token returns to the tracker, and all permit ERG/RSN goes to the owner's P2PK output. Invalid once formed.

**T4 Top up — any state → same.**
Data-inputs: none. Inputs: tracker. Outputs: recreated tracker.
Conditions: ERG increases and all tokens and registers are preserved exactly. Permissionless.

## 7. Operator permit

### 7.1 Layout and states

| Field | Content |
|---|---|
| Tokens/value | One operator token, exactly `OPERATOR_RSN_STAKE` RSN, and `PERMIT_MIN_NANOERG+OPERATOR_ERG_STAKE` nanoERG |
| R4 | `Coll[Byte]`, 33-byte owner key |
| R5 | `Coll[Byte]`, pool NFT id |
| R6 | `Long`, operator index `0..15` |
| R7 | `Long`, creation height |

States are `PRE_FORMATION_ACTIVE`, `LOCKED_ACTIVE` after the tracker reaches 16, and terminal `CLOSED`. The sixteenth admission locks every permit without spending it. A recreated permit preserves value, tokens, script, and every register.

### 7.2 Actions

**P0 Vote — LOCKED_ACTIVE → LOCKED_ACTIVE; executes with R0.**
Data-inputs: pool tracker identified by R5. Inputs: permit and pending dispute. Outputs: identical permit and recreated dispute.
Conditions: tracker R4(R6) equals permit R4, `proveDlog(decodePoint(R4))` signs the transaction, and R0 writes the supplied event digest into this index's previously empty vote slot.

**P1 Exit — PRE_FORMATION_ACTIVE → CLOSED; executes with T3.**
Data-inputs: none. Inputs: permit and tracker. Outputs: recreated tracker and owner collateral output.
Conditions: T3's unanimous signatures and tracker updates hold; the permit is destroyed and its operator token returns to the tracker. No exit exists from `LOCKED_ACTIVE`.

## 8. Dispute

### 8.1 Layout and states

| Field | Content |
|---|---|
| Token/value | One dispute token and exactly `DISPUTE_MIN_NANOERG` |
| R4 | `Coll[Byte]`, `originDealBoxId` |
| R5 | `Coll[Byte]`, `vaultId||nonce`, 40 bytes |
| R6 | `Coll[Long]`, `[createdHeight, votingDeadline, reportKind, result, finalHeight]` |
| R7 | `Coll[Coll[Byte]]`, `[poolId, dealId]` |
| R8 | `Coll[Coll[Byte]]`, 16 vote slots, each empty or a 32-byte event digest |
| R9 | `Coll[Byte]`, empty unless `PAID`, then winning event digest |
| Constants | `PERMIT_SCRIPT_HASH`, quorum, voting/cleanup/burn periods |

Creation sets every vote slot and R9 empty, result=`PENDING`, finalHeight=0, and `votingDeadline=createdHeight+VOTING_PERIOD`. States are `PENDING` (0), `PAID` (1), `NOT_PAID` (2), and terminal `MERGED` or `BURNED`. Final reports cannot accept votes or change result. Recreation preserves value, token, script, R4, R5, R7, created height, voting deadline, and report kind; R8 and R9 change only as stated below.

### 8.2 Actions

**R0 Vote — PENDING → PENDING; executes with P0.**
Data-inputs: pool tracker identified by dispute R7(0), whose R9(1) matches the dispute-token id. Inputs: dispute and permit. Outputs: recreated dispute and identical permit.
Conditions: `HEIGHT<=votingDeadline`; var 1 selects an empty slot; var 2 is a 32-byte digest; the permit has `PERMIT_SCRIPT_HASH` and the registered index/key. Only that slot changes.

**R1 Finalize PAID — PENDING → PAID.**
Data-inputs: none. Inputs: dispute. Outputs: recreated dispute.
Conditions: var 1 is a 32-byte digest with at least nine identical R8 votes. Set result, finalHeight=HEIGHT, and R9. Permissionless, including after voting closes.

**R2 Finalize NOT_PAID — PENDING → NOT_PAID.**
Data-inputs: none. Inputs: dispute. Outputs: recreated dispute.
Conditions: `HEIGHT>votingDeadline`, and every non-empty candidate occurs fewer than nine times: `R8.forall(c => c.size==0 || R8.filter(_==c).size<QUORUM)`. Set result and finalHeight; R9 remains empty.

**R3 Merge report — PAID/NOT_PAID → MERGED; executes with T2.**
Data-inputs: vault and closed-deal proof required by T2. Inputs: dispute and tracker. Outputs: recreated tracker.
Conditions: final result, cleanup delay elapsed, and the corresponding vault deal is `CLOSED`. Token and ERG return to the tracker.

**R4 Burn — any non-terminal state → BURNED.**
Data-inputs: none. Inputs: dispute. Outputs: collector-selected outputs without the dispute token.
Conditions: `HEIGHT>createdHeight+DISPUTE_BURN_DELAY`; burn the token and release the ERG.

## 9. Invariants and implementation notes

- **Quota:** commitment requires sequential nonce, unique tree insertion, `A<V`, and `O+A<backing`; every terminal deal returns its token, closes its tree entry, and subtracts exactly `A` from outstanding.
- **Lineage:** an active deal is authenticated by vault NFT, vault `tokens(2)` id, deal id, and `DEAL_SCRIPT_HASH`. A report additionally matches pool, event, report kind, and origin where applicable.
- **Payouts:** recipient hashes, fee outputs, optional UI behavior, collateral amounts, and settlement ERG are consensus-checked. No-deal resolution pays no fees.
- **Reports:** nine distinct operator keys are required for direct attestations or matching votes. Source `reportHeight`, not the later application height, determines the service deadline.
- **Disputes:** one source and one destination dispute are allowed per deal. Each permit writes one slot; a final `PAID` names one quorum digest, while `NOT_PAID` proves no quorum.
- **Lifecycle:** frozen vaults accept no new commitments; existing deals still settle. Withdrawal requires its delay, zero outstanding, and all deal tokens. Pool membership is immutable at 16.
- **Cleanup:** a dispute report cannot be cleaned while its deal is active. Positive collateral and deal-token entries are preserved in every non-terminal vault.
- **Off-chain trust:** pools validate foreign inclusion, confirmations, event uniqueness, payment deadlines, reorgs, and any taint policy. Height durations use nominal two-minute blocks.

Before deployment, compile and cost every contract and run prover/interpreter tests for: canonical encoding; direct and dispute reports; stale direct reports; report-height deadlines; no-deal at `H0+360` versus `H0+361`; user payout at the service-deadline boundary; zero/default UI fees; duplicate votes/nonces/disputes; `A=V` rejection and `A=V-1` acceptance; last-deal-token rejection; frozen-vault settlement; and cleanup with active versus closed obligations. The nine-Schnorr paths and nested quorum counting require particular size/cost review.

Reference: `seed/rosen-intents-draft-2.md`, `contracts/src/main/ergoscript/vault.es`, `monero-oracle.md`, `ergo-intents-crosschain.md`, and EIP-0006.

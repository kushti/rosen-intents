# Rosen Intents — EIP-0006 On-chain Contract Specification (v1)

**Status:** draft; Commit, all deal actions, the pool/permit/dispute actions, and vault withdrawal announcement/completion are compiled and prover/interpreter tested. Vault TopUp and Freeze remain sketches; full protocol cost review is pending.
**Companion to:** `seed/rosen-intents-draft-2.md`.
**Format:** [EIP-0006](https://github.com/ergoplatform/eips/blob/master/eip-0006.md).

This specification covers the Ergo contracts and off-chain deployment tracking, not foreign-chain observation or UI negotiation. Pool selection is restricted to tracked pools. Version 1 uses signed `payoutAmount`, commitment-height timers, direct quorum attestations for optimistic settlement, and voting dispute boxes as fallback. `UI_FEE_BPS = 5` and `UI_RECIPIENT_HASH` are compile-time deployment constants, so the UI fee is always created. Foreign payment facts remain oracle attestations, not ErgoScript proofs.

## Contents

1. [Conventions](#1-conventions)
2. [Deal terms and evidence](#2-deal-terms-and-evidence)
3. [Shared timing, fees, and trees](#3-shared-timing-fees-and-trees)
4. [Vault](#4-vault)
5. [Deal](#5-deal)
6. [Pool tracker](#6-pool-tracker)
7. [Operator permit](#7-operator-permit)
8. [Dispute](#8-dispute)
9. [Contract interactions](#9-contract-interactions)
10. [Invariants and implementation notes](#10-invariants-and-implementation-notes)

## 1. Conventions

- All hashes are Ergo `blake2b256`. Token, asset, vault, pool, deal, origin-box, event, and recipient identifiers are 32 bytes unless stated otherwise.
- `recipientHash = blake2b256(propositionBytes)`. A payout output carries actual `propositionBytes` of length `1..1024`; the contract compares its hash.
- External addresses are `1..256` bytes of UTF-8 text in the chain registry's standard format for that address type. Binary addresses use the registry's text encoding.
- Numeric encodings `i8`, `i16`, `i32`, and `i64` are signed big-endian two's-complement values corresponding to `Byte`, `Short`, `Int`, and `Long`. `bytes(n)` is an `i16` length followed by `n` bytes. Lengths, heights, indices, nonces, timestamps, and chain ids are non-negative; amounts are positive unless explicitly optional. Intermediate arithmetic uses signed 256-bit `BigInt` where needed.
- `ZERO_32` means 32 zero bytes. `A` means `payoutAmount`, `V` the vault's collateral balance, and `O` its outstanding amount.
- Every input has its own context extension. Var 0 is `action * 10 + selfOutputIndex`, where the output index is `0..9` and zero for a destroyed box. Additional variables are named in the actions. Unknown actions fail.
- Every named authenticated input or data-input is unique. Filters check script/token identity before reading registers. Output indices must exist. Builder inputs, change, and miner-fee outputs are otherwise unconstrained.
- Template hashes `DEAL_SCRIPT_HASH`, `TRACKER_SCRIPT_HASH`, `PERMIT_SCRIPT_HASH`, and `DISPUTE_SCRIPT_HASH` are deployment constants. `SOURCE_REPORT_ACTION_NFT` through `USER_PAYOUT_ACTION_NFT` identify the five deal action contracts. Pool ids live in boxes so pool templates are shared. Vault/deal authentication uses the vault NFT, the deal token at vault `tokens(2)`, and `DEAL_SCRIPT_HASH`; action contracts authenticate the deal-core hash, so no cyclic vault/deal hash constant is used.

Common constants:

| Constant | Value | Constant | Value |
|---|---:|---|---:|
| `OPERATOR_COUNT` | 8 | `QUORUM` | 5 |
| `INITIAL_DISPUTE_TOKENS` | 100,000,000 | `INITIAL_OPERATOR_TOKENS` | 8 |
| `OPERATOR_RSN_STAKE` | 50,000 raw RSN units | `OPERATOR_ERG_STAKE` | 500,000,000,000 nanoERG |
| `MIN_PAYOUT_AMOUNT` | 10,000 raw units | `BLOCKS_PER_HOUR` | 30 |
| `ATTESTATION_MAX_AGE` | 30 blocks | `FEE_DENOMINATOR` | 10,000 |

`VAULT_MIN_NANOERG`, `TRACKER_MIN_NANOERG`, `DEAL_MIN_NANOERG`, `DISPUTE_MIN_NANOERG`, `PERMIT_MIN_NANOERG`, and `FEE_OUTPUT_NANOERG` are deployment values sufficient for current minimum-box rules. `SETTLEMENT_RESERVE = 5 * FEE_OUTPUT_NANOERG`. `maxDisputeNanoErg >= 2 * DISPUTE_MIN_NANOERG`. Separate builder inputs pay miner fees.

### 1.1 Deployment and off-chain tracking

A deployment manifest fixes the core and action script template hashes, action NFT ids, network and ErgoTree version, token supplies, stake values, tree shapes, minimum box values, and timing/fee constants. Action boxes are authenticated by both action NFT and exact action script. Off-chain trackers recognize their creation and recreation lineages; an action NFT supplied from an unrelated script is not a tracked action box.

`Tracked` is an off-chain protocol relation, not an ErgoScript predicate. A pool, vault, action box, permit, dispute, or deal is tracked only when it descends from a recognized genesis through recognized confirmed actions in one deployment. Commit and payment reports authenticate current boxes locally; they do not prove CreatePool, AdmitOperator history, or CreateVault inside their transactions.

Conforming indexers, UIs, services, relayers, and oracle software resolve ids through tracked state. Terms and report requests referencing unknown ids are ignored. An improperly bootstrapped object receives no protocol-state entry and no oracle watch, stamp, vote, report, settlement, or UI-discovery support. The chain may accept a manually constructed transaction involving such an object, but it is outside this protocol's off-chain security and liveness guarantees.

If a singleton is spent outside a recognized action, burned, or loses its required layout, its lineage ends. A later valid-looking output with the same NFT is not resurrected as a successor. Independent indexers applying these rules to the same confirmed chain derive the same tracked state; tracking establishes conformance, not operator honesty, independence, reputation, or liveness.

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
| 8 | `sourceAmount` | `i64` | 17 | `maxDisputeNanoErg` | `i64` |
| 9 | `destinationChain` | `i32` | | |

`dealId = blake2b256(ASCII("RID1") || encodedDealTerms)`.

Decoders use `Global.fromBigEndianBytes[Short]`, `[Int]`, and `[Long]` for fixed-width signed integers rather than manual zero-padding. They reject non-canonical lengths, trailing bytes, negative values, zero amounts, invalid ranges, `A < MIN_PAYOUT_AMOUNT`, and `maxDisputeNanoErg` outside the signed `i64` range or below `2 * DISPUTE_MIN_NANOERG`. Commit's exact ERG equality and vault-minimum rule provide its upper bound. The attestation pool id comes from the vault. `UI_FEE_BPS = 5` and the 32-byte `UI_RECIPIENT_HASH` are compile-time deployment constants, not deal-term fields.

`payoutAmount` is the signed collateral amount reserved and used for payout and fee calculations. It is not implicitly `sourceAmount` or `minimumReceiveAmount`; the user accepts the amount as part of the signed terms.

### 2.2 Schnorr signatures and stamps

A signature has a 65-byte core: compressed nonce point `R` (33 bytes) and scalar `z` (32-byte big-endian), with `z` below the secp256k1 order. The contract reads only that core and ignores any trailing bytes, so extended encodings are intentionally malleable. `z` and challenge `e` are decoded as unsigned big-endian integers with `Global.fromBigEndianBytes[UnsignedBigInt]`, and exponentiation uses `expUnsigned`; no sign-bit accommodation or nonce grinding is needed. For key `P` and group order `q`:

```text
e = blake2b256(R || signedMessage || compressed(P)) mod q
verify g^z = R * P^e
```

The service signs `ASCII("RIS1") || encodedDealTerms` with vault R4.

A quorum stamp is exactly five operator indices and five signatures. Indices are strictly increasing `Byte` values `0..7`, and each signature uses the corresponding key in the payment/attestation tracker's R4. Duplicate or reordered indices fail.

- Pre-deal attestation signs `ASCII("RIA1") || attestationPoolId || dealId`.
- A direct payment attestation signs `ASCII("RIP1") || paymentPoolId || dealId || reportKind || eventDigest || i64(reportHeight)`. `reportKind` is one byte: 0 source, 1 destination.

`attestationPoolId` is vault R9. `paymentPoolId` is the source pool for kind 0 and the destination pool for kind 1. The signed pool id must equal the authenticated tracker's NFT, preventing replay across pools even when they share operator keys.

The pre-deal stamp attests readiness and nonce uniqueness off-chain. Equivocation is two different signed deal terms for one vault/nonce, with at least one stamped.

### 2.3 Payment reports

Every `eventDigest` commits off-chain to `dealId`, foreign transaction id, payer, recipient, asset, amount, and foreign inclusion height. A source event must satisfy the user-payment deadline; a destination event must satisfy the deal's service deadline. These foreign-chain checks are oracle duties.

A payment report has one of two equivalent forms. In either form, the tracker is formed and its pool NFT matches the relevant deal role. Conforming pool selection and oracle processing use only tracked FORMED pools; the authentication below checks the current transaction and does not independently prove pool genesis or admission history.

| Form | Authentication | `reportHeight` and digest |
|---|---|---|
| Direct | Source/destination tracker **data-input** plus a valid direct payment stamp | Signed fields; require `reportHeight >= H0` and `0 <= HEIGHT - reportHeight <= ATTESTATION_MAX_AGE` |
| Dispute | Source/destination tracker and finalized `PAID` dispute as **inputs**, with `DISPUTE_SCRIPT_HASH` and matching pool, token, deal, origin-box id, and report kind | `dispute.finalHeight` and `dispute.R9`; no age limit |

For a dispute report, the context-supplied digest and height must equal R9 and finalHeight. A `PENDING` or `NOT_PAID` box is not a positive payment report. A `NOT_PAID` result used for timeout resolution is authenticated and spent by the same checks. Every consumed dispute returns its token and ERG to the tracker atomically through CloseDispute and cannot be referenced afterward. A tracker appearing as an input is not duplicated as a data-input; fee logic reads R7 from either occurrence. Direct reports avoid creating dispute boxes in the optimistic case.

## 3. Shared timing, fees, and trees

### 3.1 Timing

All deadlines use Ergo block heights, “After X” means `HEIGHT > X`.

| Constant | Blocks | Meaning |
|---|---:|---|
| `USER_PAYMENT_DEADLINE` | 180 | Six-hour source-event policy enforced by oracles |
| `DISPUTE_OPEN_EARLIEST` | 120 | Source dispute opens at `H0+120` |
| `DISPUTE_OPEN_LATEST` | 360 | Last source-dispute height and earliest no-deal resolution boundary |
| `SERVICE_PAYMENT_EXTENSION` | 180 | Service deadline is source `reportHeight + 180` |
| `VOTING_PERIOD` | 180 | Dispute voting duration |
| `WITHDRAWAL_COMMIT_GRACE` | 720 | One day of commitments after announcement |
| `WITHDRAWAL_DELAY` | 5,040 | One week before final withdrawal |
| `DISPUTE_BURN_DELAY` | 788,400 | Three 365-day years before token burn |

A source dispute opens in `ACTIVE` while `H0+120 <= HEIGHT <= H0+360`. A destination dispute opens in `USER_PAID` while `HEIGHT <= serviceDeadline`. No-deal merge requires `HEIGHT > H0+360` and, if a source dispute exists, its finalized `NOT_PAID` result. User payout requires `HEIGHT > serviceDeadline` and, if a destination dispute exists, its finalized `NOT_PAID` result.

### 3.2 Fees

All fees are denominated in raw collateral-token units. `payoutAmount` is the collateral amount reserved by the deal. Fee rates are expressed in basis points: 5 bps means 0.05%, and 20 bps means 0.20%.

Each fee output is calculated separately. Multiplication uses overflow-safe signed 256-bit `BigInt`, followed by floor division; any rounding remainder stays with the payout recipient.

```text
uiSuccessFee = floor(payoutAmount * UI_FEE_BPS / 10000)
uiDisputeFee = floor(payoutAmount * (2 * UI_FEE_BPS) / 10000)

successFee =
  3 * floor(payoutAmount * 5 / 10000)
  + uiSuccessFee

disputeFee =
  2 * floor(payoutAmount * 20 / 10000)
  + floor(payoutAmount * 5 / 10000)
  + uiDisputeFee
```

For service-favored success, the first term pays 0.05% to each of the source, destination, and attestation pools. For user payout, the first term pays 0.20% to each payment pool and the second pays 0.05% to attestation. The compile-time `UI_FEE_BPS` is 5 and is doubled only for user payout.

| Outcome | Source pool | Destination pool | Attestation pool | UI | Collateral result |
|---|---:|---:|---:|---:|---|
| Service-favored success | 5 bps | 5 bps | 5 bps | `UI_FEE_BPS` | Vault receives `payoutAmount-successFee` |
| User payout | 20 bps | 20 bps | 5 bps | `2*UI_FEE_BPS` | Backup receives `payoutAmount-disputeFee`; vault receives 0 |
| No deal | 0 | 0 | 0 | 0 | Vault receives `A` |

The compile-time UI rate preserves 20-bps success and 55-bps dispute totals before rounding. Pool output hashes come from tracker R7; UI output hashes come from the compile-time `UI_RECIPIENT_HASH`, and backup hashes come from the signed terms. Every fee/backup output carries exactly `FEE_OUTPUT_NANOERG`, funded by the deal's settlement reserve. Reusing a pool in several roles does not merge its role fees.

### 3.3 Authenticated trees

AVL keys and values are never deleted or changed. Both trees are strictly insert-only (`insertAllowed = true`, `updateAllowed = removeAllowed = false`).

| Tree | Key | Value | Use |
|---|---|---|---|
| Vault deals | `longToByteArray(nonce + 1)` (8 bytes) | `dealId` | Insert on commit; preserve unchanged thereafter |
| Pool disputes | `vaultId || nonce` (40 bytes) | `originDealBoxId` | Insert on first dispute; lookup again when one pool serves both payment roles |

Sequential nonces make a separate deal-id uniqueness tree unnecessary because `dealId` commits to vault id and nonce. The deals tree uses 8-byte keys containing `nonce + 1`, which preserves lexicographic order and keeps nonce 0 above the AVL negative-infinity sentinel.

## 4. Vault

### 4.1 CreateVault

CreateVault is a genesis transaction schema, not a spend action of an existing vault. Prior token setup follows Ergo minting rules and supplies a distinct vault NFT of amount 1 and a deal-token id. The creation transaction consumes them with the chosen existing collateral asset and creates exactly one vault output with:

- the deployment vault script, at least `VAULT_MIN_NANOERG`, and ordered tokens `(vault NFT, 1)`, `(collateral id, initial V > 0)`, `(deal-token id, MAX_DEALS)`;
- the service owner key, an empty insert-only 8-byte-key/32-byte-value deals tree, `lastNonce = -1`, withdrawal height 0, `[outstanding = 0, flags = 0]`, and the NFT id of a tracked FORMED attestation pool;
- deal-core, action, tracker, minimum-value, timing, and fee parameters from the same deployment manifest.

There are no child deals at genesis. An indexer starts a vault record only when every condition matches. Wrong initial accounting, tree, token layout or supply, registers, collateral, or deployment parameters means the vault is not tracked at all.

A tracker subsequently creates a deal record only from a valid Commit spending the current tracked vault and using tracked source, destination, and attestation pools. Valid merges return the deal token and reduce outstanding; other recognized vault actions update tracked state under their specified guards. A spend outside the recognized actions ends the tracked vault lineage. Thus valid genesis plus valid transitions inductively preserves vault backing, while a hand-created vault with external deal tokens or hidden obligations is ignored.

### 4.2 Layout and states

A vault reserves collateral and deal tokens in child deal boxes. `backing = V + O`; every non-terminal vault has `V > 0`, equivalently `0 <= O < backing`. Only CompleteWithdrawal may drain the vault.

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

### 4.3 State transition diagram

```text
[*] --CreateVault--> OPERATING
OPERATING --AnnounceWithdrawal announce--> WITHDRAWAL_GRACE
WITHDRAWAL_GRACE --grace expires--> WITHDRAWAL_WAIT
WITHDRAWAL_WAIT --CompleteWithdrawal delay + owner signature--> WITHDRAWN
OPERATING / WITHDRAWAL_GRACE / WITHDRAWAL_WAIT --Freeze--> FROZEN
FROZEN --CompleteWithdrawal announced + delay + owner signature--> WITHDRAWN

Self transitions:
  OPERATING:         Commit, TopUp, NoDealMerge/ServiceMerge/UserPayout
  WITHDRAWAL_GRACE:  Commit, NoDealMerge/ServiceMerge/UserPayout
  WITHDRAWAL_WAIT:   NoDealMerge/ServiceMerge/UserPayout
  FROZEN:            TopUp/AnnounceWithdrawal if R7=0, NoDealMerge/ServiceMerge/UserPayout
```

### 4.4 Actions

The current deployment disables TopUp and Freeze with `sigmaProp(false)`. AnnounceWithdrawal and CompleteWithdrawal are implemented as specified below; the live canary excludes their broadcast but tests them through the interpreter and AppKit.

**Commit — OPERATING/WITHDRAWAL_GRACE → same.**
Off-chain prerequisites: the current vault and selected source, destination, and attestation pools are tracked. These prerequisites are not replaced by the local on-chain checks.
Data-inputs: source, destination, and attestation trackers, all formed and authenticated. Source is at index 0; destination is at index 1 when different from source, otherwise it reuses index 0. A distinct attestation tracker follows the listed payment trackers (index 1 when source and destination share, otherwise index 2); otherwise it reuses the matching payment tracker. Inputs: one vault. Outputs: recreated vault and deal.
Conditions: valid terms with `nonce = R6.lastNonce+1`; valid service signature and pre-deal stamp; deals-tree insert `nonce -> dealId`; `A < V` (equivalently `O+A < backing`), `SELF.tokens(2)._2 > 1`. Let `dealErg = DEAL_MIN_NANOERG+maxDisputeNanoErg+SETTLEMENT_RESERVE`, computed without overflow. The new deal has exactly `deal.value == dealErg`, while vault output loses `A` collateral at `tokens(1)`, one deal token at `tokens(2)`, and exactly `dealErg`, leaving `SELF.value-dealErg >= VAULT_MIN_NANOERG`; R6 increments and R8 outstanding adds `A`. The rest of the deal output satisfies §5.1. Vars: 1 terms, 2 service signature, 3 indices, 4 signatures, 5 insert proof, 7 deal output index.

**TopUp — OPERATING or FROZEN with R7=0 → same.**
Data-inputs: none. Inputs: vault. Outputs: recreated vault.
Conditions: collateral/ERG do not decrease, at least collateral increases or ERG grows by `MIN_TOPUP_NANOERG`, and every register and token id/position is preserved. No signature. Announced vaults cannot top up.

**Final merges: NoDealMerge, ServiceMerge, UserPayout — any non-terminal state → same; corresponding deal is terminal.**
Data-inputs: those required by NoDealMerge/ServiceMerge/UserPayout. Inputs: vault, exactly one authenticated deal, and the corresponding action-NFT box at input 2. Outputs: recreated vault, recreated action box, and settlement outputs required by the deal action.
Conditions: the deal token returns at `tokens(2)`; R5 is preserved unchanged; outstanding decreases by exactly `A`; positive collateral and deal-token entries remain. No owner signature or AVL update proof is required. The vault authenticates the deal script, deal token, and vault id in deal R6; the corresponding NoDealMerge/ServiceMerge/UserPayout deal action validates the exact vault transition and settlement outputs.

| Vault action | Deal action | Vault collateral increase | Vault ERG increase |
|---|---|---:|---:|
| NoDealMerge | NoDealMerge | `A` | `deal.value` |
| ServiceMerge | ServiceMerge | `payoutAmount-successFee` | `deal.value-4*FEE_OUTPUT_NANOERG` |
| UserPayout | UserPayout | 0 | `deal.value-5*FEE_OUTPUT_NANOERG` |

NoDealMerge/ServiceMerge increase positive collateral; UserPayout preserves it. The UI output is mandatory because `UI_FEE_BPS = 5`.

**Freeze — any non-frozen state → FROZEN.**
Data-inputs: formed attestation tracker identified by R9. Inputs: vault. Outputs: identical vault except flags.
Conditions: two canonically encoded messages for this vault and the same nonce have different deal ids, both service signatures verify, and one has a valid pre-deal stamp. Commit is forbidden afterward; merges and withdrawal continue, and TopUp follows its normal R7 guard. Only already committed deals are resolved after freezing; version 1 has no recovery commitment for an uncommitted evidence message. Vars: 2 signature A, 3 indices, 4 signatures, 8 terms A, 9 terms B, 10 signature B.

**AnnounceWithdrawal — unannounced state → WITHDRAWAL_GRACE (or FROZEN with R7 set).**
Data-inputs: none. Inputs: vault. Outputs: identical vault except R7.
Conditions: old R7=0, new R7>=HEIGHT, and `proveDlog(R4)`. R7 cannot later be cleared or moved.

**CompleteWithdrawal — announced state → WITHDRAWN.**
Data-inputs: none. Inputs: vault. Outputs: owner-selected.
Conditions: `HEIGHT > R7+WITHDRAWAL_DELAY` and `proveDlog(R4)`. The vault and its tokens may be drained even with outstanding obligations or missing deal tokens. Any deals left open are abandoned: their boxes and reserved collateral become permanently unspendable because every settlement action requires the vault at `INPUTS(0)`. Under timely pool operation, deals are expected to resolve well before the withdrawal delay.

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
| Constants | `vaultId`, `TRACKER_SCRIPT_HASH`, `DISPUTE_SCRIPT_HASH`, `SOURCE_REPORT_ACTION_NFT` through `USER_PAYOUT_ACTION_NFT`, minimum ERG values, timing/fee constants |

States are `ACTIVE` (code 0, serviceDeadline=0) and `USER_PAID` (code 1, serviceDeadline set by the source report). Terminal states are `MERGED_NO_DEAL`, `MERGED_SERVICE`, and `MERGED_USER`, none of which leaves a deal box. Flag bit 0 records a source dispute and bit 1 a destination dispute. The first dispute sets R8 to the input `SELF.id`; later actions preserve it. All recreations preserve everything except state, serviceDeadline, flags, first-origin assignment, and ERG spent on dispute creation.

### 5.2 State transition diagram

```text
[*] --Commit--> ACTIVE
ACTIVE --OpenDispute source dispute--> ACTIVE
ACTIVE --SourceReport--> USER_PAID
ACTIVE --NoDealMerge after H0+360 / required NOT_PAID--> MERGED_NO_DEAL
USER_PAID --OpenDispute destination dispute--> USER_PAID
USER_PAID --ServiceMerge destination PAID--> MERGED_SERVICE
USER_PAID --UserPayout timeout / required NOT_PAID--> MERGED_USER
MERGED_NO_DEAL / MERGED_SERVICE / MERGED_USER --> [*]
```

### 5.3 Actions

Each action spends a persistent action-NFT box at input 2. Every action contract binds that input to `SELF`, requires exactly one expected action NFT of amount 1, and requires an output with the same proposition, full token collection, and at least its input ERG. The deal core independently authenticates the action NFT and recreation. Each action contract also authenticates the deal-core hash and validates the transition independently. SourceReport/OpenDispute place the deal at input 0. NoDealMerge/ServiceMerge/UserPayout place the vault at input 0 and deal at input 1. Optional tracker/dispute inputs are at positions 3/4.

**SourceReport — ACTIVE → USER_PAID.**
Data-inputs: source tracker for the direct form; none for the dispute form. Inputs: deal and action box, plus source tracker and source `PAID` dispute in the dispute form. Outputs: recreated deal at output 0, recreated action box at output 1, and recreated source tracker at output 2 selected by both the tracker input's var 1 and the dispute input's var 1 in the dispute form.
Conditions: authenticate a kind-0 report under §2.3 and set `serviceDeadline = reportHeight+SERVICE_PAYMENT_EXTENSION`; in the dispute form, CloseDispute consumes the report and returns its token and ERG. All other funds, terms, origin id, and flags are preserved. Vars: 1 report form (0 direct, 1 dispute), 2 eventDigest, 3 reportHeight, 4 indices, 5 signatures (direct form only).

**OpenDispute — ACTIVE or USER_PAID → same; executes with CreateDispute.**
Data-inputs: vault, authenticating the deal token at `tokens(2)`. Inputs: deal, action box, and selected pool tracker. Outputs: recreated deal at output 0, recreated tracker at output 1, new dispute at output 2, and recreated action box at output 3.
Conditions: kind 0 requires `ACTIVE`, no source flag, and `H0+120 <= HEIGHT <= H0+360`; kind 1 requires `USER_PAID`, no destination flag, and `HEIGHT<=serviceDeadline`. Set the flag and first origin id, move exactly `DISPUTE_MIN_NANOERG` from deal to dispute, preserve collateral/state/deadline, and create the initial dispute in §8.1. Vars: 1 report kind, 2 dispute output, 3 AVL proof, 4 tree mode (0 insert, 1 lookup), 6 recreated deal output, 12 recreated tracker output.

**NoDealMerge — ACTIVE → MERGED_NO_DEAL.**
Data-inputs: none. Inputs: vault, deal, and action box, plus source tracker and source `NOT_PAID` dispute if the source flag is set. Outputs: recreated vault at output 0, recreated action box at output 1, and recreated source tracker at output 2 selected by both the tracker input's var 1 and the dispute input's var 1 if a report is consumed.
Conditions: `HEIGHT > H0+360`; any open source dispute is finalized `NOT_PAID` and consumed through CloseDispute, returning its token and ERG. All deal collateral and deal ERG return to the vault; no fees are paid. Var 1 selects the vault output.

**ServiceMerge — USER_PAID → MERGED_SERVICE.**
Data-inputs: source, destination, and attestation role trackers in the direct form; source and attestation trackers in the dispute form. Role trackers are deduplicated: destination reuses source when their pool ids match, and a distinct attestation tracker follows the listed payment trackers. The destination tracker is also an input in the dispute form and is not duplicated as a data-input. Inputs: vault, deal, and action box, plus destination tracker and destination `PAID` dispute in the dispute form. Outputs: recreated vault at output 0, three pool-fee outputs and UI output at outputs 1-4, recreated action box at output 5, and recreated destination tracker at output 6 selected by both the tracker input's var 1 and the dispute input's var 1 in the dispute form.
Conditions: authenticate a kind-1 report under §2.3; in the dispute form, CloseDispute consumes it and returns its token and ERG. Pay `floor(payoutAmount * 5 / 10000)` to each pool and `uiSuccessFee` to UI, using the recipients and output ERG rules in §3.2. Vault receives `payoutAmount-successFee` collateral and the remaining deal ERG. Vars: 1 report form, 2 eventDigest, 3 reportHeight, 4 indices, 5 signatures (direct only), 6 vault output, 7 source fee, 8 destination fee, 9 attestation fee, 10 UI output.

**UserPayout — USER_PAID → MERGED_USER.**
Data-inputs: source, destination, and attestation role trackers when no destination dispute exists; otherwise source and attestation trackers. Role trackers are deduplicated: destination reuses source when their pool ids match, and a distinct attestation tracker follows the listed payment trackers. The destination tracker is also an input when a destination dispute is consumed and is not duplicated as a data-input. Inputs: vault, deal, and action box, plus destination tracker and destination `NOT_PAID` dispute if the destination flag is set. Outputs: recreated vault at output 0, three pool-fee outputs, UI output, and backup output at outputs 1-5, recreated action box at output 6, and recreated destination tracker at output 7 selected by both the tracker input's var 1 and the dispute input's var 1 if a report is consumed.
Conditions: `HEIGHT > serviceDeadline`; any open destination dispute is finalized `NOT_PAID` and consumed through CloseDispute, returning its token and ERG. Pay `floor(payoutAmount * 20 / 10000)` to each payment pool, `floor(payoutAmount * 5 / 10000)` to attestation, and `uiDisputeFee` to UI. Backup receives `payoutAmount-disputeFee` collateral and proposition bytes whose hash is R5. Every fee/backup output carries exactly `FEE_OUTPUT_NANOERG`; remaining deal ERG returns to the vault. Vars: 1 vault output, 2 source fee, 3 destination fee, 4 attestation fee, 5 UI output, 6 backup output.

## 6. Pool tracker

### 6.1 CreatePool

CreatePool is a genesis transaction schema, not a spend action of an existing tracker. Prior token setup follows Ergo minting rules and supplies distinct ids for the pool NFT of amount 1, the dispute token with `INITIAL_DISPUTE_TOKENS`, and the operator token with `INITIAL_OPERATOR_TOKENS`. The creation transaction consumes those tokens and creates exactly one tracker output with:

- the deployment tracker script, at least `TRACKER_MIN_NANOERG`, and ordered tokens `(pool NFT, 1)`, `(dispute token, INITIAL_DISPUTE_TOKENS)`, `(operator token, INITIAL_OPERATOR_TOKENS)`;
- eight empty key slots and an empty insert-only 40-byte-key/32-byte-value dispute tree;
- `formedCount = 0`, `quorum = 5`, `votingPeriod = 180`, the deployment RSN/ERG stake parameters, a 32-byte fee-recipient hash, the accepted external RSN token id, and token-id registers containing the actual operator and dispute token ids.

CreatePool creates no permits and cannot initialize a tracker as FORMED. An indexer starts a pool record only when every genesis condition matches. A tracker with the right script and NFT but wrong initial keys, tree, parameters, token ids or supplies, or formation count is not tracked at all.

### 6.2 Layout and states

| Field | Content |
|---|---|
| Tokens | Pool NFT, amount 1; dispute token, initially 100,000,000; operator token, initially 8. Their ids are in R9 |
| R4 | `Coll[Coll[Byte]]`, 8 slots, each empty or a 33-byte operator key |
| R5 | `AvlTree`, pool dispute tree |
| R6 | `Coll[Long]`, `[formedCount, quorum=5, votingPeriod=180, operatorRsnStake, operatorErgStake]` |
| R7 | `Coll[Byte]`, 32-byte pool fee recipient hash |
| R8 | `Coll[Byte]`, RSN token id |
| R9 | `Coll[Coll[Byte]]`, `[operatorTokenId, disputeTokenId]` |
| Constants | `PERMIT_SCRIPT_HASH`, `DISPUTE_SCRIPT_HASH`, minimum ERG values, stake/timing constants |

States are `FORMING` (`0<=formedCount<8`), `FORMED` (`formedCount=8`), and terminal `DISSOLVED` after a valid DissolvePool spend. While the tracker is active, R7–R9, quorum, voting period, and stake parameters never change; R4 changes only through AdmitOperator and R5 through CreateDispute. DissolvePool destroys the tracker and every permit.

### 6.3 State transition diagram

```text
[*] --CreatePool--> FORMING
FORMING --AdmitOperator if count<8--> FORMING
FORMING --AdmitOperator eighth admission--> FORMED
FORMED --CreateDispute / CloseDispute--> FORMED
FORMED --DissolvePool 5-of-8--> DISSOLVED
DISSOLVED --> [*]

Membership is immutable after formation; dissolution is the only terminal transition.
```

### 6.4 Actions

**AdmitOperator — FORMING → FORMING or FORMED.**
Data-inputs: none. Inputs: tracker and permit funding. Outputs: recreated tracker at output 0, operator permit at output 1, and recreated action box at output 2.
Conditions: var 1 selects an empty key slot; var 2 supplies a new unique key; every existing operator and the new key signs; R4 and formedCount update; one operator token and exactly `OPERATOR_RSN_STAKE` RSN plus `PERMIT_MIN_NANOERG+OPERATOR_ERG_STAKE` nanoERG move into the permit. Var 3 selects the permit output. Admission at count 8 is impossible.

Off-chain, a pool advances only through a confirmed AdmitOperator spending its currently tracked tracker and tracked AdmitOperator action box. The indexer creates a permit record only from the resulting exact permit output; permit-shaped boxes from other transactions are not tracked. A pool becomes FORMED in tracked state only after eight such admissions, with zero operator tokens in the tracker and one current tracked permit per index. Tracker CreateDispute and CloseDispute update tracked state only when their complete authenticated transitions match.

**CreateDispute — FORMED → FORMED; executes with OpenDispute.**
Data-inputs: vault whose `tokens(2)._1` equals the deal's `tokens(0)._1`. Inputs: tracker and deal. Outputs: recreated tracker, deal, and dispute.
Conditions: report kind matches the pool role; an authenticated insert adds `(vaultId,nonce)->originDealBoxId`, or a lookup returns the same entry when this pool serves both roles; one dispute token moves to a correctly initialized dispute containing `DISPUTE_MIN_NANOERG`. Deal flags allow at most one dispute per role. CreateDispute is validated by OpenDispute and uses OpenDispute's context variables.

**CloseDispute — FORMED → FORMED; executes with the corresponding deal action.**
Data-inputs: none. Inputs: tracker and finalized dispute, together with the boxes required by the executing deal action. Outputs: recreated tracker and the deal action's outputs.
Conditions: the dispute contract validates that the dispute's pool id, dispute-token id, deal id, origin-box id, and report kind match the deal; its result is source `PAID` for SourceReport, source `NOT_PAID` for NoDealMerge, destination `PAID` for ServiceMerge, or destination `NOT_PAID` for UserPayout. The dispute is destroyed. The tracker core requires a dispute box bound to this pool at input 4 and independently checks the recreated tracker selected by its var 1: the same proposition, the input tracker ERG plus dispute ERG, the complete token vector with one returned dispute token, and unchanged R4-R9. The dispute contract checks the final result, the same refund and the deal relation. A direct deal action without a consumed dispute cannot spend a tracker. No AVL proof or independent time-based cleanup is used.

The predeployment checks for this transition are in `specs/pool-close-dispute-predeployment.md`.

**DissolvePool — FORMED → DISSOLVED.**
Data-inputs: none. Inputs: tracker at `INPUTS(0)`, fee/change input at `INPUTS(1)`, dissolve action at `INPUTS(2)`, and all eight permits in operator-index order at `INPUTS(3..10)`; exactly 11 inputs. Outputs: eight owner P2PK refunds at positions `0..7` and tokenless tracker residual at position 8, followed by an optional exact action successor and fee/change outputs. The reference factory burns the dissolve action NFT.
Conditions: five sorted distinct operator indices sign `"RPD1" || poolNftId || trackerBoxId` with the tracker keys. Every refund returns its permit's exact ERG and `operatorRsnStake` RSN to the permit owner's registered key. Tracker ERG goes to R7 without tokens. Pool NFT, operator tokens, and remaining tracker dispute tokens are burned and forbidden in every output. If the dissolve action NFT remains in an output, exactly one output must preserve its script and complete token collection with at least its input ERG. Otherwise the action NFT is burned. Pool action code is 3; var 0 is `30`, var 1 the five indices, and var 2 the signatures.

Dissolution does not require a global proof that all disputes or deals are settled. Once permits are destroyed, remaining disputes cannot receive new votes; existing finalization rules and the delayed dispute Burn path still apply.

## 7. Operator permit

### 7.1 Layout and states

| Field | Content |
|---|---|
| Tokens/value | One operator token, exactly `OPERATOR_RSN_STAKE` RSN, and `PERMIT_MIN_NANOERG+OPERATOR_ERG_STAKE` nanoERG |
| R4 | `Coll[Byte]`, 33-byte owner key |
| R5 | `Coll[Byte]`, pool NFT id |
| R6 | `Long`, operator index `0..7` |
| R7 | `Long`, creation height |

States are `PRE_FORMATION_ACTIVE`, `LOCKED_ACTIVE` after the tracker reaches 8, and terminal `DISSOLVED` after the pool's DissolvePool action. Admission locks the permit stake until dissolution, and the eighth admission enables voting without spending the permits. A recreated permit preserves value, tokens, script, and every register on Vote.

A tracked permit is created only by a tracked AdmitOperator and updated only by a valid Vote recreation. Since admission fixes the exact stake and Vote preserves the entire permit, every subsequently tracked permit retains that stake by induction. Direct reports use current keys from a tracked FORMED pool, and dispute processing uses only that pool's tracked permits; neither path needs permit history or extra permit data-inputs in its transaction.

### 7.2 State transition diagram

```text
[*] --AdmitOperator issue permit--> PRE_FORMATION_ACTIVE
PRE_FORMATION_ACTIVE --eighth AdmitOperator admission--> LOCKED_ACTIVE
LOCKED_ACTIVE --Vote--> LOCKED_ACTIVE
LOCKED_ACTIVE --DissolvePool--> DISSOLVED
DISSOLVED --> [*]
```

### 7.3 Actions

**Vote — LOCKED_ACTIVE → LOCKED_ACTIVE; executes with the dispute Vote action.**
Data-inputs: pool tracker identified by R5. Inputs: permit and pending dispute. Outputs: identical permit and recreated dispute.
Conditions: tracker R4(R6) equals permit R4, `proveDlog(decodePoint(R4))` signs the transaction, and the dispute Vote action writes the supplied event digest into this index's previously empty vote slot. Every other permit action code is rejected.

**DissolvePool — LOCKED_ACTIVE → DISSOLVED; executes with the pool DissolvePool action.**
Data-inputs: none. Inputs: all eight permits at `INPUTS(3..10)` beside the tracker, fee input, and dissolve action. Outputs: exact owner ERG/RSN refunds.
Conditions: the dissolve action at `INPUTS(2)` carries the deployment dissolve NFT and validates the formed tracker, all permits, five signatures, owner refunds, residual, and token burns. The action is spent without required recreation. The permit's guarded dissolve branch does not use its Vote context variables. No unilateral owner exit exists.

## 8. Dispute

### 8.1 Layout and states

| Field | Content |
|---|---|
| Token/value | One dispute token and exactly `DISPUTE_MIN_NANOERG` |
| R4 | `Coll[Byte]`, `originDealBoxId` |
| R5 | `Coll[Byte]`, `vaultId||nonce`, 40 bytes |
| R6 | `Coll[Long]`, `[createdHeight, votingDeadline, reportKind, result, finalHeight]` |
| R7 | `Coll[Coll[Byte]]`, `[poolId, dealId]` |
| R8 | `Coll[Coll[Byte]]`, 8 vote slots, each empty or a 32-byte event digest |
| R9 | `Coll[Byte]`, empty unless `PAID`, then winning event digest |
| Constants | `PERMIT_SCRIPT_HASH`, quorum, voting and burn periods |

Creation sets every vote slot and R9 empty, result=`PENDING`, finalHeight=0, and `votingDeadline=createdHeight+VOTING_PERIOD`. States are `PENDING` (0), `PAID` (1), `NOT_PAID` (2), and terminal `CONSUMED` or `BURNED`. Final reports cannot accept votes or change result. Recreation preserves value, token, script, R4, R5, R7, created height, voting deadline, and report kind; R8 and R9 change only as stated below.

### 8.2 State transition diagram

```text
[*] --OpenDispute/CreateDispute--> PENDING
PENDING --Vote--> PENDING
PENDING --FinalizePaid quorum--> PAID
PENDING --FinalizeNotPaid deadline without quorum--> NOT_PAID
PAID / NOT_PAID --CloseDispute--> CONSUMED
PENDING / PAID / NOT_PAID --Burn after three years--> BURNED
CONSUMED / BURNED --> [*]
```

### 8.3 Actions

**Vote — PENDING → PENDING; executes with the permit Vote action.**
Data-inputs: pool tracker identified by dispute R7(0), whose R9(1) matches the dispute-token id. Inputs: dispute and permit. Outputs: recreated dispute and identical permit.
Conditions: `HEIGHT<=votingDeadline`; var 1 selects an empty slot; var 2 is a 32-byte digest; the permit has `PERMIT_SCRIPT_HASH` and the registered index/key. Only that slot changes. Indexers and operators accept votes only for the pool's tracked permits and disputes.

**FinalizePaid — PENDING → PAID.**
Data-inputs: none. Inputs: dispute. Outputs: recreated dispute.
Conditions: var 1 is a 32-byte digest with at least five identical R8 votes. Set result, finalHeight=HEIGHT, and R9. Permissionless, including after voting closes.

**FinalizeNotPaid — PENDING → NOT_PAID.**
Data-inputs: none. Inputs: dispute. Outputs: recreated dispute.
Conditions: `HEIGHT>votingDeadline`, and every non-empty candidate occurs fewer than five times: `R8.forall(c => c.size==0 || R8.filter(_==c).size<QUORUM)`. Set result and finalHeight; R9 remains empty.

**CloseDispute — PAID/NOT_PAID → CONSUMED; executes with the pool CloseDispute action.**
Data-inputs: none. Inputs: dispute, tracker, and the executing deal action's boxes. Outputs: recreated tracker and the deal action's outputs.
Conditions: the result is exactly the one required by the deal action; the dispute is destroyed; and its token and ERG return to the tracker. Var 1 selects the recreated tracker output. A dispute cannot be spent outside one of these settlement paths.

**Burn — any non-terminal state → BURNED.**
Data-inputs: none. Inputs: dispute. Outputs: collector-selected outputs without the dispute token.
Conditions: `HEIGHT>createdHeight+DISPUTE_BURN_DELAY`; burn the token and release the ERG.

## 9. Contract interactions

Direct payment reports use tracker data-inputs. Dispute reports are spending inputs consumed with their deal action; every CloseDispute consumption returns the dispute token and ERG to its tracker atomically. The action text remains normative.

### 9.1 Deployment and off-chain discovery

1. Indexers recognize the deployment manifest and tracked action-box lineages, matching both action NFT and exact action script.
2. They discover exact CreatePool transactions, track AdmitOperator transitions and their exact permits, and mark a pool FORMED only after eight tracked admissions. Vote recreations update the current tracked permit boxes while preserving their stake.
3. They discover exact CreateVault transactions whose attestation pools are already tracked FORMED pools, then follow recognized vault transitions.
4. Services advertise only tracked vaults, and UIs offer only tracked pools and vaults. Attestation operators stamp only terms whose vault and pools are tracked; payment operators watch, vote on, and report only tracked deals.
5. Valid Commit transactions create tracked deals, and recognized dispute/report/merge actions update them. Unknown or malformed genesis outputs are ignored, and an unrecognized singleton spend ends that tracked lineage.
6. A valid DissolvePool removes the active pool and all permits and records a terminal dissolved-pool id in snapshots. The reference factory burns the dissolve action NFT and the indexer retires it. Contract-valid exact recreation of the action NFT is not yet a tracked multi-pool lifecycle. Reorg replay restores the pre-dissolution pool when the dissolution block is rolled back.

### 9.2 Commitment and optimistic success

1. User and service agree canonical terms. The service signs them, and the attestation pool returns a 5-of-8 `attestationPoolId`-bound pre-deal stamp.
2. **Commit:** the user submits terms, service signature, stamp, and AVL proof to the vault. The vault creates the deal with `payoutAmount` and one deal token.
3. **SourceReport direct:** the source pool supplies a kind-0 direct attestation as a data-input. The deal enters `USER_PAID` and sets `serviceDeadline = reportHeight + 180`.
4. **ServiceMerge direct:** the destination pool supplies a kind-1 direct attestation. No dispute boxes are created in either report path.
5. **ServiceMerge:** the deal and vault merge. The deal token and collateral minus `successFee` return to the vault; source, destination, and attestation pools each receive 0.05%, and UI receives `uiSuccessFee` when enabled.

### 9.3 Source dispute and no-deal flow

1. **OpenDispute/CreateDispute:** a relayer opens a kind-0 dispute. The deal and source tracker create a `PENDING` source dispute with one dispute token and `DISPUTE_MIN_NANOERG`.
2. **Vote:** operator permits vote; the source dispute finalizes through FinalizePaid (`PAID`) or FinalizeNotPaid (`NOT_PAID`).
3. **Source `PAID`:**
   - **SourceReport:** the deal applies the report and enters `USER_PAID`, setting `serviceDeadline` from the dispute's `finalHeight`.
   - **CloseDispute:** the report is consumed, and its token and ERG return to the source tracker.
4. **Source `NOT_PAID`:**
   - **NoDealMerge:** after `H0+360`, the deal and vault merge with no deal and no fees.
   - **CloseDispute:** the report is consumed, and its token and ERG return to the source tracker.

### 9.4 Destination settlement after USER_PAID

1. If needed, **OpenDispute/CreateDispute** opens a kind-1 destination dispute before `serviceDeadline`; operators **Vote**, then **FinalizePaid** or **FinalizeNotPaid** resolves the dispute.
2. **Destination `PAID` — success:** **ServiceMerge** uses either a direct attestation or the finalized dispute, merges the deal and vault, and pays success fees. The dispute form consumes the report through **CloseDispute**, returning token and ERG to the destination tracker.
3. **Destination `NOT_PAID` or no report:** after `serviceDeadline`, **UserPayout** pays the backup recipient `payoutAmount-disputeFee` and completes the vault merge. If a destination dispute exists, **CloseDispute** consumes its `NOT_PAID` report and returns token and ERG to the destination tracker.
4. Abandoned disputes that are not consumed by a deal remain until **Burn** destroys them after three years.

### 9.5 Pool formation and voting interaction

1. **CreatePool:** an exact genesis output starts a tracked FORMING pool; malformed or directly FORMED genesis outputs are ignored.
2. **AdmitOperator:** the tracker issues an operator permit with one operator token and the required RSN/ERG stake. Existing operators and the new key approve. Only these exact outputs enter the tracked permit set.
3. The eighth AdmitOperator admission moves the tracker to `FORMED` and every permit to `LOCKED_ACTIVE`; no further admissions or other membership changes are possible.
4. **Vote:** a tracked permit authorizes one vote slot in a dispute and is recreated unchanged, inductively preserving its stake. Admission is irreversible, and the tracker has no TopUp action.
5. **DissolvePool:** five operators sign the current tracker, all eight permits are consumed, owner stakes are refunded, protocol tokens are burned, and the indexer enters terminal `DISSOLVED`.

## 10. Invariants and implementation notes

- **Recognized genesis:** CreatePool and CreateVault must exactly match their deterministic transaction schemas. Directly formed trackers, foreign permit-shaped boxes, and vaults with nonzero initial obligations or external deal tokens are not tracked.
- **Tracked lineage:** an object remains tracked only through recognized confirmed actions with authenticated action NFT/script pairs. An unrecognized singleton spend ends its lineage, and a later valid-looking successor is not recognized.
- **Permit stake:** exact RSN/ERG stake is fixed by tracked AdmitOperator creation and preserved by every Vote recreation, so no additional permit data-input or stake reproof is required in Commit, reports, or votes. DissolvePool returns each exact stake to its registered owner.
- **Pool actions:** a tracker accepts AdmitOperator (0), CreateDispute (1), CloseDispute (2), and DissolvePool (3); retired TopUp code 4 and all unknown actions are rejected.
- **Vault backing:** CreateVault starts with all deal tokens, no child deals, and zero outstanding. Tracked Commit and merge transitions preserve the relationship among collateral, outstanding, deal tokens, and child deals.
- **Quota:** commitment requires sequential nonce, unique tree insertion, `A<V` (equivalently `O+A<backing`), and every terminal deal returns its token, preserves the insert-only tree, and subtracts exactly `A` from outstanding.
- **Local authentication:** an active deal is authenticated by vault NFT, vault `tokens(2)` id, deal id, and `DEAL_SCRIPT_HASH`. A report additionally matches pool, event, report kind, and origin where applicable. These local checks do not prove CreatePool or CreateVault history.
- **Payouts:** recipient hashes, fee outputs, compile-time UI configuration, collateral amounts, and settlement ERG are consensus-checked. No-deal resolution pays no fees.
- **Reports:** five distinct operator keys are required for direct attestations or matching votes. Source `reportHeight`, not the later application height, determines the service deadline.
- **Disputes:** one source and one destination dispute are allowed per deal. Each permit writes one slot; a final `PAID` names one quorum digest, while `NOT_PAID` proves no quorum.
- **Lifecycle:** frozen vaults accept no new commitments; existing deals still settle. Withdrawal requires its delay and owner authorization. Withdrawing with open deals permanently strands those deals and their reserved collateral. Admission and pool membership are immutable at 8 after formation; only a 5-of-8 DissolvePool action ends the pool and unlocks permit stakes.
- **Report lifecycle:** a dispute is consumed atomically by its deal action, returning its token and ERG to the tracker. It cannot be deleted independently while a deal needs it; abandoned disputes remain until the three-year burn path. Positive collateral and deal-token entries are preserved in every non-terminal vault.
- **Off-chain trust:** conforming software discovers and uses only tracked deployments, pools, vaults, permits, and deals. Tracking proves protocol conformance, not operator honesty, independence, reputation, or liveness. Pools validate foreign inclusion, confirmations, event uniqueness, payment deadlines, reorgs, and any taint policy. Height durations use nominal two-minute blocks.

Before deployment, compile and cost every contract and run prover/interpreter tests for: canonical encoding; direct and dispute reports; stale direct reports; report-height deadlines; no-deal at `H0+360` versus `H0+361`; user payout at the service-deadline boundary; default UI fee arithmetic; duplicate votes/nonces/disputes; `A=V` rejection and `A=V-1` acceptance; last-deal-token rejection; frozen-vault settlement; atomic report consumption and replay rejection; abandoned-dispute burn; and DissolvePool quorum, exact refunds, residual, action retirement, missing/foreign permits, and protocol-token burns. The five-Schnorr paths and nested quorum counting require particular size/cost review.

Off-chain tracking tests must cover exact CreatePool acceptance; exclusion of directly FORMED or otherwise malformed genesis; eight valid admissions and duplicate/missing admission exclusion; foreign permit-shaped boxes remaining untracked; stake preservation across repeated Vote recreations; unrecognized tracker/action/vault successor spends ending their lineages; exact CreateVault acceptance; rejection of nonzero initial outstanding, wrong trees, and hidden deal-token supplies; tracked deal creation only from tracked vaults and pools; and independent indexers deriving identical tracked state from the same confirmed chain.

Reference: `seed/rosen-intents-draft-2.md`, `contracts/src/main/ergoscript/rosen_vault.es`, `contracts/src/main/ergoscript/rosen_deal.es`, `contracts/src/main/ergoscript/rosen_pool_dissolve.es`, the five `rosen_deal_*.es` action contracts, and EIP-0006.

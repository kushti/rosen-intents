# Rosen Intents — EIP-0006 On-chain Contract Specification (v1)

**Status:** draft for ErgoScript implementation; no any contract in this document
**Normative companion to:** `seed/rosen-intents-draft-2.md`.
**Format:** [EIP-0006](https://github.com/ergoplatform/eips/blob/master/eip-0006.md).

This document specifies the Ergo boxes and transactions for collateralized cross-chain swap deals. It does not specify how an oracle observes a foreign blockchain, how a UI negotiates a quote, or how a user chooses a pool. Those are off-chain duties. An Ergo contract authenticates commitments, reports, token flows, heights, and payouts; it cannot establish that a foreign-chain payment actually occurred.

The protocol uses four principal box types: vault, deal, pool tracker, and dispute—and an auxiliary operator-permit box. All hashes below are Ergo's `blake2b256`. All numeric values use ErgoScript's signed types (`Byte`, `Short`, `Int`, and `Long`). Token and collateral amounts are non-negative `Long` values in `0 .. 2^63-1`. Intermediate arithmetic uses the signed 256-bit `BigInt` where needed to avoid overflow.

## Contents

- [1. Common definitions](#1-common-definitions)
- [2. Canonical deal terms and signatures](#2-canonical-deal-terms-and-signatures)
- [3. Heights and fees](#3-heights-and-fees)
- [4. Authenticated trees](#4-authenticated-trees)
- [5. Contract: Vault](#5-contract-vault)
- [6. Contract: Deal](#6-contract-deal)
- [7. Contract: Pool Tracker](#7-contract-pool-tracker)
- [8. Contract: Operator Permit](#8-contract-operator-permit)
- [9. Contract: Dispute](#9-contract-dispute)
- [10. Transaction shapes and global invariants](#10-transaction-shapes-and-global-invariants)
- [11. Implementation boundary cases](#11-implementation-boundary-cases)
- [12. Clarifications and limits](#12-clarifications-and-limits)

## 1. Common definitions

### 1.1 Identifiers and byte strings

- `vaultId`, `poolId`, `originDealBoxId`, and `dealId` are exactly 32 bytes.
- A chain identifier is a non-negative signed 32-bit integer (`Int`) assigned by the off-chain chain registry and encoded as four big-endian two's-complement bytes.
- An external asset identifier is the chain registry's canonical 32 bytes long string.
- An external address is stored as `1..256` bytes of UTF-8 text. The chain registry defines the standard text format for each address type—for example, Bech32 for Bitcoin or `0x`-prefixed hexadecimal for Ethereum. If a chain uses binary addresses, they are converted to the registry's text format before being included in the deal.
- An Ergo recipient is stored as a 32-byte `recipientHash = blake2b256(propositionBytes)`. The payout output carries the actual `propositionBytes`, with length `1..1024`; the contract recomputes and compares the hash without decoding the address.
- `bytes(n)` in the deal encoding means a signed 16-bit big-endian two's-complement length (`Short`) followed by exactly `n` bytes. Lengths must be non-negative and are further limited by each field. Empty external addresses and assets are invalid.
- Encoding names `i8`, `i16`, `i32`, and `i64` mean signed two's-complement big-endian values corresponding to ErgoScript `Byte`, `Short`, `Int`, and `Long`. Heights and indices must be non-negative; heights are widened to `Long` before register storage or arithmetic.

### 1.2 Action selection and output references

Every spending input has its own context extension. Variable `0` is a `Byte` equal to `action * 10 + selfOutputIndex`. `selfOutputIndex` is `0..9` and selects the recreated input box in `OUTPUTS`; it is zero when the action destroys the input box. Actions with additional output indices use the variable numbers listed for that action. Any unknown action fails.

An output selected by an index must exist. All filters over inputs or data-inputs must test the expected script or token before reading registers. Every singular authenticated input or data-input named by an action is unique: zero or more than one matching box fails. Additional unrelated builder inputs and data-inputs are permitted.

### 1.3 Common deployment constants

| Constant | Value | Meaning |
|---|---:|---|
| `BLOCKS_PER_HOUR` | 30 | Nominal Ergo two-minute blocks; only heights are enforced |
| `OPERATOR_COUNT` | 16 | Number of operator positions in a pool |
| `QUORUM` | 9 | Matching votes or pre-deal attestations required |
| `INITIAL_DISPUTE_TOKENS` | 100,000,000 | Supply held by a new pool tracker |
| `INITIAL_OPERATOR_TOKENS` | 16 | Supply held by a new pool tracker |
| `OPERATOR_RSN_STAKE` | 50,000 | Raw RSN-token units per operator permit |
| `OPERATOR_ERG_STAKE` | 500,000,000,000 | 500 ERG in nanoERG per operator permit |
| `MIN_SECURED_AMOUNT` | 10,000 | Minimum raw collateral units reserved by a deal |
| `FEE_DENOMINATOR` | 10,000 | Basis-point denominator |

`VAULT_MIN_NANOERG`, `DEAL_MIN_NANOERG`, `DISPUTE_MIN_NANOERG`, `PERMIT_MIN_NANOERG`, and `FEE_OUTPUT_NANOERG` are deployment constants large enough to satisfy current Ergo minimum-box-value requirements. `SETTLEMENT_RESERVE = 5 * FEE_OUTPUT_NANOERG`. A deal's signed `maxDisputeNanoErg` must be at least `2 * DISPUTE_MIN_NANOERG`; it funds at most one source-payment dispute and one destination-payment dispute.

Miner fees are paid by a separate transaction-builder input. They are not deducted from collateral and are not part of the token equations below.

### 1.4 Contract authentication

Each deployment pins the relevant *template* script hashes as constants: `DEAL_SCRIPT_HASH`, `TRACKER_SCRIPT_HASH`, `PERMIT_SCRIPT_HASH`, and `DISPUTE_SCRIPT_HASH`. Pool, operator, and dispute token ids live in registers, so all pools share the tracker/permit/dispute template hashes. A script must not create a cyclic hash dependency. In particular:

- a vault authenticates a deal by the deal-token id at its `tokens(2)._1`, vault id, and `DEAL_SCRIPT_HASH`;
- a deal authenticates its vault by vault NFT and the deal-token id at vault `tokens(2)._1`, not by a vault-script constant that would cycle back to `DEAL_SCRIPT_HASH`;
- a deal authenticates a report by `DISPUTE_SCRIPT_HASH`, the pool's dispute-token id from a tracker data-input, origin deal-box id, pool id, and report kind;
- a tracker authenticates a deal by its vault data-input and the deal-token id at that vault's `tokens(2)._1`;
- a tracker authenticates new dispute and permit outputs by their template script hashes;
- a pool NFT authenticates its tracker data-input, and the vault NFT authenticates its vault data-input.

Token ids and script hashes alone do not replace register checks.

## 2. Canonical deal terms and signatures

### 2.1 Encoding

`encodedDealTerms` is the concatenation of these fields, in this order, with no padding or trailing bytes:

| # | Field | Encoding |
|---:|---|---|
| 0 | `version` | `i8 = 1` (one byte `0x01`) |
| 1 | `vaultId` | 32 bytes, the vault NFT id |
| 2 | `nonce` | `i64` big-endian, sequential within the vault |
| 3 | `sourceChain` | `i32` big-endian |
| 4 | `sourceAsset` | `bytes(1..64)` |
| 5 | `sourceAddress` | `bytes(1..256)` |
| 6 | `serviceDepositAddress` | `bytes(1..256)` |
| 7 | `backupRecipientHash` | 32 bytes, `blake2b256` of the backup output's `propositionBytes` |
| 8 | `sourceAmount` | `i64` big-endian |
| 9 | `destinationChain` | `i32` big-endian |
| 10 | `destinationAsset` | `bytes(1..64)` |
| 11 | `receivingAddress` | `bytes(1..256)` |
| 12 | `minimumReceiveAmount` | `i64` big-endian |
| 13 | `signedAt` | `i64` big-endian Unix seconds; informational on-chain |
| 14 | `sourcePoolId` | 32 bytes |
| 15 | `destinationPoolId` | 32 bytes |
| 16 | `securedAmount` | `i64` big-endian, raw units of the vault collateral token |
| 17 | `maxDisputeNanoErg` | `i64` big-endian |
| 18 | `uiRecipientHash` | 32 bytes, `blake2b256` of the UI fee output's `propositionBytes` |

The attestation pool id is read from the vault. Pool fee recipients are read from the corresponding trackers. `securedAmount` is the explicit collateralization and fee base; its economic adequacy relative to `sourceAmount` or `minimumReceiveAmount` is checked by the user and UI off-chain.

```text
dealId = blake2b256(ASCII("ROSEN_INTENTS_DEAL_V1") || encodedDealTerms)
```

Decoders must reject non-canonical or negative lengths, trailing bytes, negative chain identifiers, nonces or timestamps, zero or negative amounts, `securedAmount < MIN_SECURED_AMOUNT`, and any value outside its signed encoding's range. `maxDisputeNanoErg` must satisfy the lower bound in §1.3. Consequently, amount fields are limited to `1 .. 2^63-1`, nonce and timestamp fields to `0 .. 2^63-1`, and chain identifiers to `0 .. 2^31-1`.

### 2.2 Schnorr encoding

A Schnorr signature is 65 bytes: a 33-byte compressed secp256k1 nonce point `R`, followed by a 32-byte big-endian scalar `z`. The scalar is less than the secp256k1 group order and is encoded so ErgoScript's `byteArrayToBigInt` sees a non-negative value. Signers grind the nonce until the encoding is accepted by the sigma-state version used for deployment.

For public key `P`, the challenge is the non-negative integer represented by:

```text
e = blake2b256(R || signedMessage || compressed(P)) mod q
```

where `q` is secp256k1 group order.

Verification is `g^z = R * P^e`. Implementations must use the repository's established strong-Fiat–Shamir ErgoScript pattern and must not replace the hash with SHA-256 or a foreign-chain hash.

The two signed messages are distinct:

```text
serviceMessage = ASCII("ROSEN_INTENTS_SERVICE_V1") || encodedDealTerms
attestationMessage = ASCII("ROSEN_INTENTS_ATTEST_V1") || dealId
```

The service key is vault `R4`. An attestation stamp contains exactly nine operator indices and nine signatures. Indices are `Byte` values `0..15`, strictly increasing, and position `i` signs with tracker `R4(indices(i))`. Strict ordering rejects duplicates and fixes the verification order. The tracker data-input must be identified by the vault's attestation pool NFT and have all 16 positions filled.

A valid stamp proves only that nine registered keys signed `dealId`. Operators check off-chain that they have not stamped a different deal for the same `(vaultId, nonce)`. On-chain equivocation handling is vault action V5.

### 2.3 Payment events and reports

A payment claim is identified by a 32-byte `eventDigest`. The source and destination pool specifications define the canonical event bytes for their chains. Those bytes must commit to at least `dealId`, transaction id, payer, recipient, asset, amount, and foreign inclusion height. Ergo contracts treat the event bytes as off-chain evidence and carry only their digest.

A dispute result is:

| Code | Name | Meaning |
|---:|---|---|
| 0 | `PENDING` | Voting is open; not a payment report |
| 1 | `PAID` | At least nine distinct operator positions voted for one `eventDigest` |
| 2 | `NOT_PAID` | Voting deadline passed and no digest reached nine votes |

A pool operator votes `PAID` only after independently validating the event and the relevant payment deadline. In particular, a source event must satisfy the deal's six-hour user-payment deadline and a destination event must satisfy the six-hour service-payment deadline. Ergo cannot check a foreign timestamp; this is an oracle duty, not a consensus-enforced foreign-chain proof.

## 3. Heights and fees

### 3.1 Timing constants

| Constant | Height delta | Source duration |
|---|---:|---:|
| `NO_DEAL_CLAIM_EARLIEST` | 60 | 2 hours |
| `NO_DEAL_CLAIM_DELAY` | 120 | 4 hours |
| `DISPUTE_OPEN_EARLIEST` | 120 | 4 hours |
| `USER_PAYMENT_DEADLINE` | 180 | 6 hours |
| `SERVICE_PAYMENT_EXTENSION` | 180 | 6 hours |
| `DISPUTE_OPEN_LATEST` | 360 | 12 hours |
| `VOTING_PERIOD` | 180 | 6 hours |
| `WITHDRAWAL_COMMIT_GRACE` | 720 | 1 day |
| `WITHDRAWAL_DELAY` | 5,040 | 7 days |
| `DISPUTE_CLEANUP_DELAY` | 21,600 | 30 days |
| `DISPUTE_BURN_DELAY` | 788,400 | 365-day years × 3 |

Let `H0` be the deal commitment height. All comparisons below are explicit; “after X” means `HEIGHT > X`, while “at X” is accepted.

### 3.2 Timing rules

The state machines are defined with their contracts: vault in §5.4, deal in §6.4, pool tracker in §7.4, operator permit in §8.4, and dispute in §9.4. The constants in §3.1 are the only protocol clocks. Foreign payment timestamps and the signed `signedAt` field do not drive on-chain transitions.

### 3.3 Fee arithmetic

The fee base is always `A = securedAmount`. For a basis-point rate `b`:

```text
fee(A, b) = floor(A * b / 10000)
```

The multiplication is performed in signed 256-bit `BigInt`, or proven not to overflow before signed `Long` multiplication. The result must fit in a non-negative `Long`. Each party's fee is rounded down independently; the rounding remainder stays with the payout recipient. `A >= 10000` makes every configured non-zero rate produce at least one raw token unit.

```text
successFee = 4 * fee(A, 5)
disputeFee = 2 * fee(A, 20) + fee(A, 5) + fee(A, 10)
```

These sums, not `fee(A,20)` or `fee(A,55)`, are normative: independently rounded outputs can differ from rounding the aggregate rate.

| Outcome | Source pool | Destination pool | Attestation pool | UI | Total | Collateral returned to vault |
|---|---:|---:|---:|---:|---:|---:|
| Service-favored success | 5 bps | 5 bps | 5 bps | 5 bps | `successFee` (20 bps before rounding) | `A - successFee` |
| User payout | 20 bps | 20 bps | 5 bps | 10 bps | `disputeFee` (55 bps before rounding) | 0 |
| No deal | 0 | 0 | 0 | 0 | 0 | `A` |

A successful service-favored merge pays its four fee outputs from the reserved collateral; it does not create a user payout. A user payout creates four fee outputs and a backup output containing `A - disputeFee`. No-deal merge creates none of these outputs.

For every pool fee output, `blake2b256(OUTPUTS(i).propositionBytes)` must equal that pool tracker's R7. The UI output's proposition hash must equal the signed `uiRecipientHash`, and the backup output's proposition hash must equal the signed `backupRecipientHash`; the transaction builder cannot substitute another recipient. Each selected output's actual `propositionBytes` must have length `1..1024`. Fee and backup outputs each carry exactly `FEE_OUTPUT_NANOERG`, funded from the deal box's settlement reserve. Reusing one pool in multiple roles does not remove any role's fee output.

## 4. Authenticated trees

All trees are Ergo AVL trees. The protocol uses one deals tree per vault and one dispute tree per pool tracker. Keys are fixed-length and are never deleted. “Insert-only” below means insert-only key membership; deal status is mutable as specified. Tree flags are part of each deployment's initial `AvlTree` value and are preserved on every update:

| Tree | `insertAllowed` | `updateAllowed` | `removeAllowed` |
|---|---|---|---|
| Vault deals | true | true | false |
| Pool disputes | true | false | false |

### 4.1 Vault deals tree

```text
key    = nonce                                       // i64 big-endian, 8 bytes
value  = dealId || status                            // 32 + 1 bytes
status = 0                                           // ACTIVE
status = 1                                           // CLOSED
```

Commit inserts `(nonce, dealId || ACTIVE)` and requires `nonce == lastNonce + 1`. Since `dealId` commits to the vault id and this unique sequential nonce, no separate deal-id uniqueness tree is needed. A final deal merge performs an authenticated update from exactly `dealId || ACTIVE` to `dealId || CLOSED`. No other transition is valid. The key set and `dealId` are immutable. Freeze does not alter the tree.

### 4.2 Pool dispute tree

```text
key   = vaultId || nonce                            // 32 + 8 bytes
value = originDealBoxId                             // 32 bytes
```

The first dispute for a deal in a pool inserts this mapping. If the same pool serves both source and destination roles, the second dispute uses an authenticated lookup of the same mapping rather than inserting another key. Deal dispute flags permit at most one dispute per role, so there are at most two dispute boxes for the key. The mapping is never removed.

## 5. Contract: Vault

### 5.1 Contract

A vault holds one fungible collateral token, a singleton vault NFT, and a fixed supply of deal tokens. A commitment moves `securedAmount` collateral and one deal token into a deal box. Outstanding quota is the sum of `securedAmount` in all unmerged deal boxes.

Define:

```text
V = collateral amount in this vault box
O = outstanding amount in R8
backing = V + O
```

Every non-terminal vault must satisfy `V > 0`, equivalently `0 <= O < backing`. Commitment leaves `backing` unchanged and requires `A < V`, preserving the strict inequality. No-deal merge leaves `backing` unchanged; service and user merges reduce it by fees or by the full payout respectively. V7 is the only action allowed to remove the entire collateral balance because it destroys the vault.

### 5.2 Tokens and registers

Every non-terminal vault contains all three token entries at fixed positions with positive amounts. Token ids are read from these entries rather than duplicated in registers:

| Token | Position | Amount |
|---|---|---:|
| `vaultId` NFT | `tokens(0)` | 1 |
| Collateral token | `tokens(1)` | `V > 0` |
| Deal token | `tokens(2)` | `MAX_DEALS - activeDealCount > 0` |

| Register | Type | Content |
|---|---|---|
| R4 | `GroupElement` | Service owner key |
| R5 | `AvlTree` | Deals tree, §4.1 |
| R6 | `Long` | `lastNonce`; `-1` initially, then the most recently committed nonce |
| R7 | `Long` | Withdrawal announcement height; `0` means none |
| R8 | `Coll[Long]` | `[outstanding, flags]`; bit 0 of flags is `FROZEN`; no other flag bits are valid |
| R9 | `Coll[Byte]` | `attestationPoolId`, 32 bytes |

### 5.3 Hard-coded values

`vaultId`, `MAX_DEALS`, `DEAL_SCRIPT_HASH`, `TRACKER_SCRIPT_HASH`, `MIN_TOPUP_NANOERG`, `VAULT_MIN_NANOERG`, `DEAL_MIN_NANOERG`, `SETTLEMENT_RESERVE`, `WITHDRAWAL_COMMIT_GRACE`, `WITHDRAWAL_DELAY`, and the common timing/fee constants. Collateral and deal-token ids are read from `SELF.tokens(1)._1` and `SELF.tokens(2)._1`.

### 5.4 Vault states and transitions

The vault lifecycle is derived from `flags` and R7. Active deals and outstanding quota may exist in every non-terminal state. Withdrawal timers continue independently when a vault is frozen.

| State | Predicate | Meaning |
|---|---|---|
| `OPERATING` | `flags == 0 && R7 == 0` | Commitments and top-ups are allowed |
| `WITHDRAWAL_GRACE` | `flags == 0 && R7 > 0 && HEIGHT <= R7 + WITHDRAWAL_COMMIT_GRACE` | Withdrawal announced; stamped commitments are still allowed |
| `WITHDRAWAL_WAIT` | `flags == 0 && R7 > 0 && HEIGHT > R7 + WITHDRAWAL_COMMIT_GRACE` | No new commitments or top-ups; waiting for final withdrawal |
| `FROZEN` | `flags & FROZEN != 0` | No commitments; pending deals and withdrawal rules remain active |
| `WITHDRAWN` | No vault box exists | Terminal state |

| From | Action or event | To | Guard/effect |
|---|---|---|---|
| Deployment | Vault creation | `OPERATING` | Empty deals tree, zero outstanding, positive collateral, full deal-token supply |
| `OPERATING` | V0 commit | `OPERATING` | Adds one obligation and one active deal |
| `OPERATING` | V1 top up | `OPERATING` | Adds ERG or collateral |
| Any non-terminal state | V2/V3/V4 merge | Same state | Closes one deal and releases its quota |
| Any non-frozen state | V5 equivocation | `FROZEN` | Permanently disables V0 |
| `OPERATING` or frozen with R7 = 0 | V6 announce | `WITHDRAWAL_GRACE` if not frozen; otherwise `FROZEN` with R7 set | Owner signature; R7 >= HEIGHT |
| `WITHDRAWAL_GRACE` | V0 commit | `WITHDRAWAL_GRACE` | Valid service and attestation evidence |
| `WITHDRAWAL_GRACE` | Height passes grace | `WITHDRAWAL_WAIT` | Automatic; no transaction is required |
| `WITHDRAWAL_GRACE` or `WITHDRAWAL_WAIT` | V1 top up | No transition | Forbidden because R7 is non-zero |
| Announced state | V7 complete withdrawal | `WITHDRAWN` | Delay elapsed, zero outstanding, full deal-token supply, owner signature |
| `FROZEN` with R7 = 0 | V1 top up | `FROZEN` | Allowed under the normal V1 rules; V0 remains forbidden |

**Deployment and mandatory recreation conditions.** A valid new vault has an empty deals tree, `lastNonce = -1` in R6, `outstanding = 0` and `flags = 0` in R8, `R7 = 0`, all `MAX_DEALS >= 2` deal tokens at `tokens(2)`, a positive collateral balance `V > 0` at `tokens(1)`, and at least `VAULT_MIN_NANOERG`. All quota and value addition/subtraction is checked with overflow-safe arithmetic.

Except where an action explicitly changes a field, every vault recreation preserves its script, R4–R9, NFT, deal-token amount, collateral amount, and ERG value. Every non-terminal recreation contains the NFT at `tokens(0)`, positive collateral at `tokens(1)`, and a positive deal-token balance at `tokens(2)`; only V7 may remove these entries. R7 can be set only by V6 and can never be cleared or moved by another action. Exactly one input with the same vault NFT may be spent in a transaction.

### 5.5 Context-extension values

| Var | Type | Actions | Content |
|---:|---|---|---|
| 0 | `Byte` | all | Action and recreated-vault output index, §1.2 |
| 1 | `Coll[Byte]` | V0 | `encodedDealTerms` |
| 2 | `Coll[Byte]` | V0, V5 | V0: service signature; V5: service signature for terms A |
| 3 | `Coll[Byte]` | V0, V5 | Nine sorted attestation indices; V5 attests terms A |
| 4 | `Coll[Coll[Byte]]` | V0, V5 | Nine attestation signatures |
| 5 | `Coll[Byte]` | V0 | Deals-tree AVL insert proof |
| 7 | `Byte` | V0 | Deal output index |
| 8 | `Coll[Byte]` | V5 | `encodedDealTerms` for equivocating message A |
| 9 | `Coll[Byte]` | V5 | `encodedDealTerms` for message B |
| 10 | `Coll[Byte]` | V5 | Service signature for message B |
| 1 | `Coll[Byte]` | V2, V3, V4 | Deals-tree AVL update proof |

V5 uses the attestation variables for message A; message B needs only the service signature. Variable numbers are per input, so deal and tracker inputs use their own tables without collision.

### 5.6 Action V0 — commit a deal

**Data-inputs:** The source, destination, and attestation pool trackers, one per distinct pool id. Each is authenticated by its pool NFT and `TRACKER_SCRIPT_HASH`, has all 16 operator positions filled, and has `formedCount == 16`.

**Inputs:** One operating vault.

**Outputs:** Recreated vault at `selfOutputIndex`; one deal box at var 7; builder change/fee outputs are unconstrained.

**Action conditions:**

1. `flags & FROZEN == 0`; either `R7 == 0` or `HEIGHT <= R7 + WITHDRAWAL_COMMIT_GRACE`.
2. Terms decode canonically; their vault id is this NFT and their nonce is `R6.lastNonce + 1`. The three pool ids match the data-inputs.
3. The service signature and nine-of-16 attestation stamp verify under §2.2.
4. The deals-tree AVL insert verifies against the recreated vault's R5. The new entry is `nonce -> dealId || ACTIVE`.
5. Let `A = securedAmount` and `dealErg = DEAL_MIN_NANOERG + maxDisputeNanoErg + SETTLEMENT_RESERVE`, computed without overflow. Require `A < V`, `outstanding + A < backing`, `SELF.tokens(2)._2 > 1`, and `SELF.value - dealErg >= VAULT_MIN_NANOERG`. Thus at least one deal token remains in the vault.
6. Vault output changes exactly: collateral `V -> V-A > 0` at `tokens(1)`, deal tokens `SELF.tokens(2)._2 -> SELF.tokens(2)._2 - 1 > 0` at `tokens(2)`, ERG `SELF.value -> SELF.value-dealErg`, R6 `lastNonce -> nonce`, and R8 `outstanding -> outstanding+A`. R7 and all other application state are preserved.
7. The deal output satisfies §6.2: `commitHeight = HEIGHT`, `state = ACTIVE`, empty dispute flags and origin id, one deal token, `A` collateral, and exactly `dealErg` nanoERG.

During withdrawal grace, this action is permissionless: the in-script service signature and attestation stamp replace an owner transaction signature. Before announcement, the same rule applies; no separate owner-signed path exists.

### 5.7 Action V1 — top up

**Data-inputs:** None.

**Inputs:** One vault.

**Outputs:** Recreated vault; other outputs unconstrained.

**Action conditions:** `R7 == 0`; deal tokens, collateral id, and all registers are unchanged; collateral and ERG do not decrease; the collateral remains positive at `tokens(1)` and the deal-token balance remains positive at `tokens(2)`; and either collateral strictly increases or the ERG increment is at least `MIN_TOPUP_NANOERG`. No signature is required. Top-up after announcement is forbidden.

### 5.8 Actions V2/V3/V4 — merge a final deal

**Data-inputs:** Those required by the corresponding deal action D3/D4/D5.

**Inputs:** One vault and exactly one deal box carrying this vault's deal token, naming this vault in R6(0), and protected by `DEAL_SCRIPT_HASH`.

**Outputs:** Recreated vault; settlement outputs required by D3/D4/D5.

**Common action conditions:**

1. The deal token returns to the vault, increasing its amount by exactly one. The deal box is destroyed.
2. An AVL update changes exactly the deals-tree entry `(deal.nonce, deal.dealId || ACTIVE)` to `(deal.nonce, deal.dealId || CLOSED)` in R5. Last nonce, flags, R7, owner, and configuration are preserved.
3. `outstanding` decreases by exactly `deal.securedAmount` and cannot become negative.
4. The vault and deal scripts agree on the vault output's collateral and ERG value as follows:

| Vault action | Deal action | Vault collateral increase | Vault ERG increase |
|---|---|---:|---:|
| V2 no deal | D3 | `A` | `deal.value` |
| V3 service success | D4 | `A - successFee` | `deal.value - 4*FEE_OUTPUT_NANOERG` |
| V4 user payout | D5 | 0 | `deal.value - 5*FEE_OUTPUT_NANOERG` |

5. The vault output keeps positive collateral at `tokens(1)` and a positive deal-token balance at `tokens(2)`. V2 and V3 increase the already positive collateral balance; V4 preserves it. No merge may remove either token entry.

No vault owner signature is required. Anyone may finalize a valid outcome and release quota.

### 5.9 Action V5 — freeze for equivocation

**Data-inputs:** The attestation pool tracker identified by R9, with `formedCount == 16` and all operator keys present.

**Inputs:** One vault.

**Outputs:** Recreated vault with identical value, tokens, deals tree, nonce, outstanding amount, R7, and configuration.

**Action conditions:** Messages A and B decode canonically for this vault and the same nonce; `dealId(A) != dealId(B)`; both service signatures verify; and message A has a valid nine-of-16 stamp. The only state change is setting `FROZEN`. A frozen vault rejects V0, retains V1 under its normal R7 guard, and still permits V2/V3/V4, V6, and V7.

The evidence need not prove that either message was committed. A service signature on two different full messages for one nonce, with one pool-stamped, is itself the prohibited equivocation.

### 5.10 Action V6 — announce withdrawal

**Data-inputs:** None.

**Inputs:** One vault.

**Outputs:** Recreated vault with unchanged funds and application state except R7.

**Action conditions:** Old R7 is zero, new R7 is at least `HEIGHT`, and the transaction carries `proveDlog(R4)`. Announcement is one-shot. New commitments remain possible through `R7 + WITHDRAWAL_COMMIT_GRACE`; top-up is immediately disabled.

### 5.11 Action V7 — complete withdrawal

**Data-inputs:** None.

**Inputs:** One announced vault.

**Outputs:** Owner-selected outputs.

**Action conditions:** `R7 > 0`, `HEIGHT > R7 + WITHDRAWAL_DELAY`, `outstanding == 0`, the box contains all `MAX_DEALS` deal tokens, and the transaction carries `proveDlog(R4)`. Because commitments require positive `securedAmount`, zero outstanding plus a full deal-token supply proves there is no unmerged deal. The vault box, NFT, collateral, and deal tokens may then leave according to the owner's signed transaction.

## 6. Contract: Deal

### 6.1 Contract

A deal box holds the collateral reserved for one canonical deal and one vault deal token. It has no independent owner withdrawal path. Every terminal path spends the vault and deal together, returns the deal token, updates the obligation, and releases the reserved amount according to §5.8.

### 6.2 Tokens and registers

| Token | Position | Amount |
|---|---|---:|
| Deal token from vault `tokens(2)` | `tokens(0)` | 1 |
| Collateral token from vault `tokens(1)` | `tokens(1)` | `A = securedAmount > 0` |

| Register | Type | Content |
|---|---|---|
| R4 | `Coll[Byte]` | `dealId`, 32 bytes |
| R5 | `Coll[Byte]` | `backupRecipientHash` |
| R6 | `Coll[Coll[Byte]]` | `[vaultId, sourcePoolId, destinationPoolId, attestationPoolId, uiRecipientHash]` |
| R7 | `Coll[Long]` | `[nonce, securedAmount, commitHeight, stateCode, stateHeight, maxDisputeNanoErg, disputeFlags]` |
| R8 | `Coll[Byte]` | Empty before the first dispute; thereafter the 32-byte input box id from the first dispute creation, called `originDealBoxId` |

Dispute flag bit 0 means a source dispute exists; bit 1 means a destination dispute exists. No other bits are valid. The origin id is assigned from `SELF.id` on the first dispute, not at deal creation; storing a new output's own id in its registers would be self-referential.

### 6.3 Hard-coded values

`vaultId`, `TRACKER_SCRIPT_HASH`, `DISPUTE_SCRIPT_HASH`, `DEAL_MIN_NANOERG`, `DISPUTE_MIN_NANOERG`, `SETTLEMENT_RESERVE`, `FEE_OUTPUT_NANOERG`, and all state, timing, and fee constants. Deal and collateral token ids are read from `SELF.tokens(0)._1` and `SELF.tokens(1)._1`.

### 6.4 Deal states and transitions

`stateCode` is R7(3). `stateHeight` records the height at which the current state was entered; `commitHeight = H0` never changes.

| State | Code | `stateHeight` | Meaning |
|---|---:|---|---|
| `ACTIVE` | 0 | `H0` | Committed; no accepted source-payment report |
| `NO_PAYMENT_CLAIM` | 1 | Claim-start height | Service claims that the user did not pay |
| `USER_PAID` | 2 | Source `PAID` application height | Source paid; awaiting destination report or payout timeout |
| `MERGED_NO_DEAL` | No box | — | D3 returned all reserved collateral |
| `MERGED_SERVICE` | No box | — | D4 settled in the service's favor |
| `MERGED_USER` | No box | — | D5 paid the backup recipient |

| From | Action | To | Guard/effect |
|---|---|---|---|
| Vault commitment | V0 creates deal | `ACTIVE` | Deal token and `A` collateral are reserved |
| `ACTIVE` or `NO_PAYMENT_CLAIM` | D0 source dispute | Same state | Sets source dispute flag and origin id |
| `ACTIVE` | D1 start claim | `NO_PAYMENT_CLAIM` | `HEIGHT >= H0 + NO_DEAL_CLAIM_EARLIEST`; owner signature |
| `ACTIVE` or `NO_PAYMENT_CLAIM` | D2 source paid | `USER_PAID` | Authentic final source `PAID` report |
| `ACTIVE` or `NO_PAYMENT_CLAIM` | D3 no-deal merge | `MERGED_NO_DEAL` | Timeout and any required source `NOT_PAID` report |
| `USER_PAID` | D0 destination dispute | `USER_PAID` | Sets destination flag before the service-payment deadline |
| `USER_PAID` | D4 service merge | `MERGED_SERVICE` | Authentic final destination `PAID` report |
| `USER_PAID` | D5 user merge | `MERGED_USER` | Service-payment timeout and any required destination `NOT_PAID` report |

The timing boundaries for these transitions are:

1. A source dispute may be opened while `H0 + 120 <= HEIGHT <= H0 + 360`, in `ACTIVE` or `NO_PAYMENT_CLAIM`.
2. Starting a claim does not close the source-dispute window.
3. The six-hour destination-payment interval starts when D2 applies the source `PAID` report.
4. A destination dispute may be opened in `USER_PAID` while `HEIGHT <= stateHeight + 180`.
5. User payout requires `HEIGHT > stateHeight + 180`. If a destination dispute is open, its finalized `NOT_PAID` result is mandatory; a pending dispute cannot be bypassed by timeout.
6. No-deal merge requires `HEIGHT > H0 + 360`. If a claim exists it also requires `HEIGHT > claimHeight + 120`. If a source dispute is open, its finalized `NOT_PAID` result is mandatory.

Thus a claim started at two hours cannot release quota before the 12-hour dispute-opening window closes. This deliberately reconciles the draft's overlapping timers without allowing an early no-deal merge to cut off a dispute.

**Mandatory recreation conditions.** A recreated deal preserves R4–R6, R8 after assignment, nonce, secured amount, commitment height, maximum dispute ERG, script, and both token amounts. Only state code, state height, dispute flags, pre-origin R8, and ERG spent on dispute creation may change, and only as stated below. Exactly one input carrying this deal token and deal id may occur in a deal action.

### 6.5 Context-extension values

| Var | Type | Actions | Content |
|---:|---|---|---|
| 0 | `Byte` | all | Action and recreated-deal output index |
| 1 | `Byte` | D0, D3, D4, D5 | D0: report kind, 0 source/1 destination; final actions: vault output index |
| 2 | `Byte` | D3 | Unused; reserved |
| 2 | `Byte` | D4, D5 | Source-pool fee output index |
| 3 | `Byte` | D4, D5 | Destination-pool fee output index |
| 4 | `Byte` | D4, D5 | Attestation-pool fee output index |
| 5 | `Byte` | D4, D5 | UI fee output index |
| 6 | `Byte` | D5 | Backup payout output index |

The corresponding vault input independently selects the same vault output with its own var 0. The transaction is invalid if the two selections disagree.

### 6.6 Action D0 — open a payment dispute

This action executes together with tracker action T1.

**Data-inputs:** The vault identified by R6(0), used by D0/T1 to authenticate the input's deal-token id as vault `tokens(2)._1`.

**Inputs:** One deal and the source or destination pool tracker.

**Outputs:** Recreated deal, recreated tracker, and one dispute box; other outputs unconstrained.

**Action conditions:**

1. Report kind 0 requires state `ACTIVE` or `NO_PAYMENT_CLAIM`, no source flag, and `H0 + DISPUTE_OPEN_EARLIEST <= HEIGHT <= H0 + DISPUTE_OPEN_LATEST`. The tracker input must have `TRACKER_SCRIPT_HASH` and its pool NFT must equal R6(1).
2. Report kind 1 requires state `USER_PAID`, no destination flag, and `HEIGHT <= stateHeight + SERVICE_PAYMENT_EXTENSION`. The tracker input must have `TRACKER_SCRIPT_HASH` and its pool NFT must equal R6(2).
3. Set the corresponding dispute flag. Preserve state and state height. If R8 is empty, set it to the input `SELF.id`; otherwise preserve it.
4. The recreated deal's ERG decreases by exactly `DISPUTE_MIN_NANOERG`; its value remains at least `DEAL_MIN_NANOERG + SETTLEMENT_RESERVE`. Tokens and all non-dispute registers are preserved.
5. The new dispute output receives exactly `DISPUTE_MIN_NANOERG` and satisfies §9.2, including the deal's origin id, deal id, key, pool, report kind, and `HEIGHT + VOTING_PERIOD`.

Opening a dispute is permissionless. It cannot change the payout recipient, collateral amount, deal terms, or oracle pool selection.

### 6.7 Action D1 — start a no-payment claim

**Data-inputs:** The current vault box identified by R6(0), used to authenticate its R4 owner key.

**Inputs:** One `ACTIVE` deal.

**Outputs:** Recreated deal.

**Action conditions:** `HEIGHT >= H0 + NO_DEAL_CLAIM_EARLIEST`; state becomes `NO_PAYMENT_CLAIM`; `stateHeight = HEIGHT`; funds, origin id, and dispute flags are preserved; and the transaction carries `proveDlog(vault.R4)`. This action does not close the dispute window or release quota.

### 6.8 Action D2 — apply a source PAID report

**Data-inputs:** The source pool tracker identified by R6(1), and one finalized dispute with `DISPUTE_SCRIPT_HASH`, carrying that tracker's R9(1) dispute-token id, pool id R6(1), report kind 0, result `PAID`, and matching deal id and origin deal-box id.

**Inputs:** One deal in `ACTIVE` or `NO_PAYMENT_CLAIM` with the source dispute flag set.

**Outputs:** Recreated deal.

**Action conditions:** State becomes `USER_PAID`, `stateHeight = HEIGHT`, and value, tokens, origin id, and dispute flags are preserved. The report box is not spent. Its winning event digest must be non-empty.

### 6.9 Action D3 — merge with no deal

Executes with vault action V2.

**Data-inputs:** If the source dispute flag is set, the source pool tracker and one finalized source `NOT_PAID` dispute matching §6.8's identity checks. Otherwise none.

**Inputs:** One deal in `ACTIVE` or `NO_PAYMENT_CLAIM`, and its vault.

**Outputs:** Recreated vault only from protocol funds; builder outputs unconstrained.

**Action conditions:** `HEIGHT > H0 + DISPUTE_OPEN_LATEST`; if state is `NO_PAYMENT_CLAIM`, also `HEIGHT > stateHeight + NO_DEAL_CLAIM_DELAY`; an open source dispute is finalized `NOT_PAID`. The vault receives all `A` collateral and all deal ERG, and no fee or backup output is required.

### 6.10 Action D4 — service-favored successful merge

Executes with vault action V3.

**Data-inputs:** One finalized destination `PAID` dispute with `DISPUTE_SCRIPT_HASH` and the destination tracker's dispute-token id, matching pool R6(2), report kind 1, deal id, and origin id; and the source, destination, and attestation pool trackers, one per distinct id.

**Inputs:** One `USER_PAID` deal with destination dispute flag set, and its vault.

**Outputs:** Recreated vault and four fee outputs selected by vars 2–5.

**Action conditions:** The destination report is authentic and final. Fee outputs pay `fee(A,5)` to each of the four recipients under §3.3, with exactly `FEE_OUTPUT_NANOERG` each. The vault receives `A-successFee` collateral, one deal token, and the remaining deal ERG. There is no backup payout.

### 6.11 Action D5 — user payout merge

Executes with vault action V4.

**Data-inputs:** Source, destination, and attestation trackers, one per distinct id. If the destination dispute flag is set, also one finalized destination `NOT_PAID` dispute with `DISPUTE_SCRIPT_HASH`, the destination tracker's dispute-token id, and matching pool, report kind, deal id, and origin id.

**Inputs:** One `USER_PAID` deal and its vault.

**Outputs:** Recreated vault, four fee outputs selected by vars 2–5, and backup output at var 6.

**Action conditions:**

1. `HEIGHT > stateHeight + SERVICE_PAYMENT_EXTENSION`.
2. If a destination dispute exists, its result is `NOT_PAID`; if none exists, the absence of a `PAID` report after the deadline is sufficient.
3. Fee outputs contain respectively `fee(A,20)`, `fee(A,20)`, `fee(A,5)`, and `fee(A,10)` collateral units to source pool, destination pool, attestation pool, and UI recipients.
4. The backup output contains `A-disputeFee` collateral units, its `propositionBytes` has length `1..1024`, and `blake2b256(backupOutput.propositionBytes) == R5`.
5. Each of the five non-vault outputs contains exactly `FEE_OUTPUT_NANOERG`. No collateral is returned to the vault; all remaining deal ERG after those five allocations returns to the vault.

## 7. Contract: Pool Tracker

### 7.1 Contract

A pool tracker is the singleton configuration and dispute-token reserve for one oracle pool. Before formation it issues operator permits under unanimous approval of the operators already admitted. At 16 permits the operator set, fee recipient, stake parameters, and quorum become immutable. The tracker also owns the insert-only dispute registry.

### 7.2 Tokens and registers

| Token | Amount |
|---|---:|
| `poolId` NFT | 1 |
| `disputeTokenId` from R9(1) | Initially 100,000,000; decreases on dispute creation and increases on cleanup |
| `operatorTokenId` from R9(0) | Initially 16; one per issued permit; token entry may disappear at full formation |

| Register | Type | Content |
|---|---|---|
| R4 | `Coll[Coll[Byte]]` | Exactly 16 operator-key slots; each empty before admission or a 33-byte compressed key |
| R5 | `AvlTree` | Pool dispute tree, §4.2 |
| R6 | `Coll[Long]` | `[formedCount, quorum, votingPeriod, operatorRsnStake, operatorErgStake]` |
| R7 | `Coll[Byte]` | 32-byte pool `feeRecipientHash = blake2b256(feeOutput.propositionBytes)` |
| R8 | `Coll[Byte]` | RSN token id, 32 bytes |
| R9 | `Coll[Coll[Byte]]` | `[operatorTokenId, disputeTokenId]`, each 32 bytes |

The last four R6 values must always equal the corresponding common constants. `formedCount` equals the number of non-empty R4 slots.

### 7.3 Hard-coded values

`PERMIT_SCRIPT_HASH`, `DISPUTE_SCRIPT_HASH`, `PERMIT_MIN_NANOERG`, `DISPUTE_MIN_NANOERG`, `QUORUM`, `VOTING_PERIOD`, both operator stake constants, and dispute cleanup delay. Pool, operator-token, and dispute-token ids are read from the tracker's own tokens and R9 rather than embedded in the shared template. The tracker does not depend on a deal or vault script hash.

### 7.4 Pool tracker states and transitions

The pool has no teardown path. Its lifecycle depends only on `formedCount`; dispute tokens and the dispute tree change within `FORMED` without changing the lifecycle state.

| State | Predicate | Meaning |
|---|---|---|
| `FORMING` | `0 <= formedCount < 16` | Operators may join or leave under unanimous approval |
| `FORMED` | `formedCount == 16` | Membership and configuration are immutable; disputes are enabled |

| From | Action | To | Guard/effect |
|---|---|---|---|
| Deployment | Tracker creation | `FORMING` | Empty keys and dispute tree; all operator and dispute tokens present |
| `FORMING` | T0 admit | `FORMING` if count remains below 16; otherwise `FORMED` | Adds one key and issues one permit |
| `FORMING` | T3 operator exit | `FORMING` | Removes one key and returns one operator token |
| `FORMING` or `FORMED` | T4 top up | Same state | Adds ERG only |
| `FORMED` | T1 create dispute | `FORMED` | Moves one dispute token and inserts or looks up the dispute-tree entry |
| `FORMED` | T2 cleanup dispute | `FORMED` | Returns dispute token and ERG after the cleanup guard |
| `FORMED` | T0 or T3 | No transition | Membership and stake are permanently locked |

**Deployment and mandatory recreation conditions.** A new tracker has all dispute and operator tokens, an empty dispute tree, 16 empty key slots, `formedCount = 0`, and the configured R7–R9 values. R7 is a valid Ergo recipient under §1.1. No tracker action may change the NFT, R7, R8, R9, quorum, voting period, or stake parameters. R4 and formedCount change only through T0/T3; R5 changes only through the first T1 for a key; token amounts change only as specified below.

### 7.5 Context-extension values

| Var | Type | Actions | Content |
|---:|---|---|---|
| 0 | `Byte` | all | Action and recreated-tracker output index |
| 1 | `Byte` or `Coll[Byte]` | T0, T1, T3 | T0/T3: operator index as `Byte`; T1: AVL proof bytes |
| 2 | `Coll[Byte]` or `Byte` | T0, T1, T2 | T0: new 33-byte operator key; T1: dispute output index as `Byte`; T2: vault deals-tree AVL lookup proof |
| 3 | `Byte` | T0, T1, T3 | T0: permit output index; T1: report kind; T3: owner collateral-output index |
| 4 | `Byte` | T1 | Tree mode: 0 authenticated insert, 1 authenticated lookup |

### 7.6 Action T0 — admit an operator before formation

**Data-inputs:** None.

**Inputs:** One tracker with `formedCount < 16`; funding inputs for the new permit's ERG and RSN.

**Outputs:** Recreated tracker and one operator permit at var 3.

**Action conditions:**

1. Var 1 selects an empty R4 slot. The new key is 33 bytes, is not already present in another slot, and replaces that empty slot in tracker output R4. `formedCount` increases by one.
2. Every previously admitted operator signs the transaction. This is `atLeast(formedCount_before, currentOperatorKeys)`, which is unanimous by construction; zero signatures are required for the first position. The new key also signs with `proveDlog`.
3. One operator token moves from the tracker to the permit. Dispute tokens, tracker ERG, dispute tree, and configuration are preserved.
4. The permit satisfies §8.2: selected pool and index, new owner key, one operator token, exactly `OPERATOR_RSN_STAKE` RSN, and exactly `PERMIT_MIN_NANOERG + OPERATOR_ERG_STAKE` nanoERG.

No position can be added once formedCount reaches 16.

### 7.7 Action T1 — create a dispute

Executes with deal action D0.

**Data-inputs:** The vault identified by the deal's R6(0). Its `tokens(2)._1` must equal the deal input's `tokens(0)._1`.

**Inputs:** One formed tracker and one deal selecting this pool and report kind under D0.

**Outputs:** Recreated tracker, recreated deal, and dispute at var 2.

**Action conditions:**

1. `formedCount == 16`; report kind is 0 or 1 and is consistent with the pool's role in deal R6.
2. Compute `key = deal.vaultId || deal.nonce` and `originDealBoxId` under §6.6. In tree mode 0, an authenticated insert adds `key -> originDealBoxId` and fails if the key exists. In mode 1, an authenticated lookup returns exactly `originDealBoxId` and leaves R5 unchanged.
3. Mode 1 is valid only when this same pool is used for the other payment role and that role's dispute already exists. D0's flags and report kind ensure that the new dispute is the second and final one for this key.
4. Exactly one dispute token moves from the tracker to the dispute output. Tracker ERG, operator tokens, keys, and configuration are preserved.
5. The dispute output has the script `DISPUTE_SCRIPT_HASH`, exactly `DISPUTE_MIN_NANOERG`, and the initial registers in §9.2. Its voting deadline is `HEIGHT + VOTING_PERIOD`.

### 7.8 Action T2 — merge a finalized dispute after one month

Executes with dispute action R3.

**Data-inputs:** The vault whose NFT is the first 32 bytes of dispute R5. If the vault has already been destroyed by V7, that proof is unavailable and the dispute remains until R4's three-year burn path.

**Inputs:** One tracker and one finalized dispute for this pool.

**Outputs:** Recreated tracker; builder outputs unconstrained.

**Action conditions:** `HEIGHT > dispute.createdHeight + DISPUTE_CLEANUP_DELAY`; dispute result is `PAID` or `NOT_PAID`; the AVL proof in var 2 looks up the nonce suffix of dispute R5 in vault R5 and returns exactly `dispute.dealId || CLOSED`; its dispute token returns to the tracker; all dispute ERG is added to tracker ERG; and tracker keys, tree, operator tokens, and configuration are unchanged. The dispute box is destroyed. The closed-obligation proof prevents cleanup from destroying a report that an active deal still needs.

### 7.9 Action T3 — operator exit before formation

Executes with permit action P1.

**Data-inputs:** None.

**Inputs:** One tracker with `formedCount < 16` and the permit at the operator index in var 1.

**Outputs:** Recreated tracker and one owner collateral output at var 3.

**Action conditions:** The permit authenticates under §8.2 and its index names its non-empty tracker key. The leaving owner signs, and every other currently admitted operator signs (`atLeast(formedCount_before-1, otherOperatorKeys)`). Tracker output clears that key slot, decrements formedCount, and receives the permit's operator token. The owner output is P2PK to the permit owner and receives all permit ERG and RSN. All other tracker state is unchanged. This action is invalid at or after full formation.

### 7.10 Action T4 — top up tracker ERG

**Data-inputs:** None.

**Inputs:** One tracker.

**Outputs:** Recreated tracker with greater ERG value.

**Action conditions:** Tokens and all registers are preserved exactly. Anyone may perform this action.

## 8. Contract: Operator Permit

### 8.1 Contract

An operator permit locks one operator token and the operator's RSN/ERG collateral. It authorizes one vote slot in each dispute. It cannot be split, merged, re-keyed, or emptied. Before pool formation it can be exited only through tracker action T3; after formation it has no collateral-withdrawal path.

### 8.2 Tokens, value, and registers

| Field | Content |
|---|---|
| Tokens | One `operatorTokenId` token and exactly `OPERATOR_RSN_STAKE` units of tracker R8's RSN token |
| ERG value | Exactly `PERMIT_MIN_NANOERG + OPERATOR_ERG_STAKE` at issuance; preserved thereafter |
| R4 | `Coll[Byte]`, 33-byte compressed owner key |
| R5 | `Coll[Byte]`, 32-byte pool NFT id |
| R6 | `Long`, operator index `0..15` |
| R7 | `Long`, permit creation height |

### 8.3 Hard-coded values

Stake constants and common protocol constants. The pool id is R5; the operator-token and RSN-token ids are checked against the tracker data-input. The permit template has no tracker or dispute script-hash constant, avoiding a dependency cycle.

### 8.4 Operator permit states and transitions

A permit's lifecycle is derived from its own existence and the tracker's `formedCount`. Formation changes every permit to `LOCKED_ACTIVE` without spending the permit boxes.

| State | Predicate | Meaning |
|---|---|---|
| `PRE_FORMATION_ACTIVE` | Permit exists and tracker `formedCount < 16` | Collateral may be withdrawn through unanimous T3/P1 approval |
| `LOCKED_ACTIVE` | Permit exists and tracker `formedCount == 16` | Voting is enabled; collateral and membership are locked |
| `CLOSED` | No permit box exists | Terminal state after pre-formation exit |

| From | Action or event | To | Guard/effect |
|---|---|---|---|
| Tracker `FORMING` | T0 issues permit | `PRE_FORMATION_ACTIVE` | One operator token and full RSN/ERG stake are locked |
| `PRE_FORMATION_ACTIVE` | Tracker reaches 16 operators | `LOCKED_ACTIVE` | Automatic when the sixteenth T0 admission confirms |
| `LOCKED_ACTIVE` | P0/R0 vote | `LOCKED_ACTIVE` | Permit is recreated unchanged; one dispute vote slot is written |
| `PRE_FORMATION_ACTIVE` | P1/T3 exit | `CLOSED` | Unanimous approval; stake returns to the permit owner |
| `LOCKED_ACTIVE` | P1/T3 exit | No transition | Forbidden after formation |

**Mandatory recreation conditions.** A recreated permit has exactly the same proposition bytes, ERG value, tokens, and R4–R7. P0 is the only action that recreates a permit; P1 destroys it. A transaction may contain at most one input for a given `(poolId, operatorIndex)` permit identity.

### 8.5 Context-extension values

| Var | Type | Actions | Content |
|---:|---|---|---|
| 0 | `Byte` | all | Action and recreated-permit output index; zero output index on exit |

### 8.6 Action P0 — vote in a dispute

Executes with dispute action R0.

**Data-inputs:** The pool tracker identified by R5.

**Inputs:** One permit and one pending dispute for the same pool.

**Outputs:** Recreated permit and recreated dispute.

**Action conditions:** Tracker R4(R6) equals permit R4, the transaction carries `proveDlog(decodePoint(R4))`, and the permit output's value, tokens, script, and registers are identical to the input. The dispute action independently checks that the selected vote slot was empty and writes the supplied event digest. The owner signature covers the whole transaction, including that digest.

### 8.7 Action P1 — exit before formation

Executes with tracker action T3.

**Data-inputs:** None.

**Inputs:** One pre-formation permit and its tracker.

**Outputs:** Recreated tracker and the owner collateral output required by T3.

**Action conditions:** The permit is destroyed, its operator token returns to the tracker, and its ERG/RSN go only to the owner output required by T3. The unanimous signatures and tracker updates are checked by T3. There is no P1 path when tracker `formedCount == 16`.

## 9. Contract: Dispute

### 9.1 Contract

A dispute is one-epoch voting on payment claims for one deal and one payment role. Each of the 16 operator positions may write one 32-byte event digest. Operators may vote for different digests; aggregation finds a digest with at least nine matching votes. This avoids a “first claimant wins” dispute-opening denial of service.

### 9.2 Tokens and registers

| Field | Content |
|---|---|
| Token | One `disputeTokenId` token from the creating tracker |
| ERG value | Exactly `DISPUTE_MIN_NANOERG` at creation; preserved by voting/finalization |
| R4 | `Coll[Byte]`, `originDealBoxId`, 32 bytes |
| R5 | `Coll[Byte]`, `vaultId || nonce`, 40 bytes |
| R6 | `Coll[Long]`, `[createdHeight, votingDeadline, reportKind, result, finalHeight]` |
| R7 | `Coll[Coll[Byte]]`, `[poolId, dealId]`, each 32 bytes |
| R8 | `Coll[Coll[Byte]]`, exactly 16 vote slots, each empty or one 32-byte event digest |
| R9 | `Coll[Byte]`, empty unless result is `PAID`, then the winning event digest |

At creation all vote slots and R9 are empty, result is `PENDING`, finalHeight is zero, and `votingDeadline = createdHeight + VOTING_PERIOD`. Report kind 0 is source payment; kind 1 is destination payment.

### 9.3 Hard-coded values

`PERMIT_SCRIPT_HASH`, `QUORUM`, `VOTING_PERIOD`, `DISPUTE_CLEANUP_DELAY`, and `DISPUTE_BURN_DELAY`. The pool id is R7(0); the dispute-token id is checked against the tracker when an action has a tracker input or data-input. The dispute template has no tracker script-hash constant; the pool NFT authenticates that data-input.

### 9.4 Dispute states and transitions

`result` is R6(3). `PAID` and `NOT_PAID` are final report states: votes and the winning digest can no longer change, but cleanup and delayed burn remain available.

| State | Predicate | Meaning |
|---|---|---|
| `PENDING` | `result == 0` | Voting is open; no report can be consumed by a deal |
| `PAID` | `result == 1` | One event digest reached quorum; R9 names that digest |
| `NOT_PAID` | `result == 2` | Voting expired without a quorum |
| `MERGED` | No dispute box exists | R3/T2 returned token and ERG to the tracker |
| `BURNED` | No dispute box or token exists | R4 burned the token and released the ERG |

| From | Action | To | Guard/effect |
|---|---|---|---|
| Deal with pool dispute closed | D0/T1 creation | `PENDING` | Empty votes; voting deadline is creation height plus `VOTING_PERIOD` |
| `PENDING` | R0/P0 vote | `PENDING` | Before voting deadline; writes one previously empty operator slot |
| `PENDING` | R1 finalize paid | `PAID` | At least nine votes for the supplied event digest |
| `PENDING` | R2 finalize not paid | `NOT_PAID` | Voting deadline passed and no digest has quorum |
| `PAID` or `NOT_PAID` | R3/T2 merge | `MERGED` | One month elapsed and vault obligation is proved closed |
| Any non-terminal state | R4 burn | `BURNED` | Three years elapsed; dispute token is burned |
| `PAID` or `NOT_PAID` | R0/P0 vote | No transition | Final reports are immutable |

**Mandatory recreation conditions.** A recreated dispute preserves value, token, script, R4, R5, R7, created height, voting deadline, and report kind. R0 changes only one empty vote slot. R1/R2 change result, finalHeight, and R9 as specified. A finalized dispute cannot accept votes or change its result. Exactly one dispute-token input with this dispute's R4/R5/R6/R7 identity may participate in a vote or finalization.

### 9.5 Context-extension values

| Var | Type | Actions | Content |
|---:|---|---|---|
| 0 | `Byte` | all | Action and recreated-dispute output index |
| 1 | `Byte` | R0 | Operator index `0..15` |
| 2 | `Coll[Byte]` | R0 | 32-byte event digest |
| 1 | `Coll[Byte]` | R1 | Winning 32-byte event digest |

### 9.6 Action R0 — cast one operator vote

Executes with permit action P0.

**Data-inputs:** The pool tracker identified by R7(0).

**Inputs:** One `PENDING` dispute and the permit for var 1's operator index.

**Outputs:** Recreated dispute and recreated permit.

**Action conditions:** `HEIGHT <= votingDeadline`; R8(index) is empty; var 2 is 32 bytes; the permit has `PERMIT_SCRIPT_HASH`, its R6 equals index, and its owner key equals tracker R4(index). The dispute output changes only R8(index), setting it to var 2. All funds and other registers are preserved. A second vote from the same position fails because the slot is no longer empty.

### 9.7 Action R1 — finalize PAID

**Data-inputs:** None.

**Inputs:** One `PENDING` dispute.

**Outputs:** Recreated finalized dispute.

**Action conditions:** Var 1 is 32 bytes and `R8.filter(slot => slot == winningDigest).size >= QUORUM`. Set result to `PAID`, finalHeight to `HEIGHT`, and R9 to the winning digest. This is permissionless and remains available after the voting deadline because no further votes can then be added.

### 9.8 Action R2 — finalize NOT_PAID

**Data-inputs:** None.

**Inputs:** One `PENDING` dispute.

**Outputs:** Recreated finalized dispute.

**Action conditions:** `HEIGHT > votingDeadline`, and for every non-empty candidate in R8 the number of R8 slots equal to that candidate is less than `QUORUM`. Equivalently:

```text
R8.forall(candidate =>
  candidate.size == 0 || R8.filter(slot => slot == candidate).size < QUORUM
)
```

Set result to `NOT_PAID`, finalHeight to `HEIGHT`, and keep R9 empty. This is permissionless. The candidate-count condition prevents a late `NOT_PAID` finalization from overriding an existing quorum.

### 9.9 Action R3 — merge into tracker

Executes with tracker action T2.

**Data-inputs:** The vault and closed-obligation proof required by T2.

**Inputs:** One finalized dispute and its tracker.

**Outputs:** Recreated tracker; builder outputs unconstrained.

**Action conditions:** `HEIGHT > createdHeight + DISPUTE_CLEANUP_DELAY`; result is `PAID` or `NOT_PAID`; T2 proves the corresponding vault obligation is `CLOSED`; the dispute is destroyed; and its token and ERG return to the tracker. No report register is carried forward.

### 9.10 Action R4 — burn token and collect ERG after three years

**Data-inputs:** None.

**Inputs:** One dispute older than three years.

**Outputs:** Collector-selected outputs, none carrying the dispute token.

**Action conditions:** `HEIGHT > createdHeight + DISPUTE_BURN_DELAY` and the dispute token is burned. The collector receives the box ERG. This path is available for a pending or finalized dispute and exists to recover storage-rent incentives before miners can collect an expired box.

## 10. Transaction shapes and global invariants

### 10.1 Action matrix

| Stage | Action | Authorization | Terminal? |
|---|---|---|---|
| Vault | V0 commit | Service Schnorr + nine attestation Schnorrs | No |
| Vault | V1 top up | None | No |
| Vault | V2 no-deal merge | Deal D3 conditions | Yes, for deal |
| Vault | V3 service merge | Deal D4 conditions | Yes, for deal |
| Vault | V4 user merge | Deal D5 conditions | Yes, for deal |
| Vault | V5 freeze | Two service signatures + one nine-of-16 stamp | Changes operating state |
| Vault | V6 announce | Owner transaction signature | No |
| Vault | V7 withdraw | Owner signature + delay + empty obligations | Yes, for vault |
| Deal | D0 open dispute | Pool T1 conditions | No |
| Deal | D1 no-payment claim | Vault owner signature | No |
| Deal | D2 source paid | Final source `PAID` report | No |
| Deal | D3 no-deal merge | Timeout and required `NOT_PAID` report | Yes |
| Deal | D4 service merge | Final destination `PAID` report | Yes |
| Deal | D5 user payout | Service deadline and required `NOT_PAID` report | Yes |
| Tracker | T0 admit | All existing operators + new operator | No |
| Tracker | T1 create dispute | Deal D0 conditions + AVL proof | No |
| Tracker | T2 dispute cleanup | Final report + one month + closed-obligation proof | Yes, for dispute |
| Tracker | T3 pre-formation exit | Leaving operator + all other operators | Yes, for permit |
| Tracker | T4 top up | None | No |
| Permit | P0 vote | Operator transaction signature | No |
| Permit | P1 pre-formation exit | Tracker T3 conditions | Yes |
| Dispute | R0 vote | Registered operator and empty vote slot | No |
| Dispute | R1 finalize paid | Nine matching votes | Final report |
| Dispute | R2 finalize not paid | Deadline + no quorum | Final report |
| Dispute | R3 merge | Tracker T2 conditions | Yes |
| Dispute | R4 burn | Three-year timeout | Yes |

### 10.2 Commitment

```text
DATA INPUTS   source tracker, destination tracker, attestation tracker
INPUTS        vault, separate miner-fee input
OUTPUTS       vault'       collateral -A, deal tokens -1, nonce +1, outstanding +A
              deal         collateral A, one deal token, terms-derived registers
              miner fee / builder change
```

The deals-tree proof and ten Schnorr signatures (service plus nine attestations) belong to the vault input's context extension. No private key needs to sign the Ergo transaction itself for V0.

### 10.3 Dispute creation and voting

```text
DATA INPUTS   vault (authenticates the deal-token id)
INPUTS        deal, pool tracker, separate miner-fee input
OUTPUTS       deal'         same state/collateral, dispute flag set, ERG -D
              tracker'      dispute tokens -1, dispute tree inserted or looked up
              dispute       one dispute token, ERG D, empty votes
              miner fee / builder change

DATA INPUTS   tracker
INPUTS        dispute, operator permit, separate miner-fee input
OUTPUTS       dispute'      one empty vote slot set to eventDigest
              permit'       identical value, tokens, and registers
              miner fee / builder change
```

A second transaction finalizes the report without spending the permit. The deal later reads the finalized dispute as a data-input; it does not consume the report.

### 10.4 Settlement

```text
DATA INPUTS   required finalized report(s), three pool trackers per distinct id
INPUTS        vault, deal, separate miner-fee input
OUTPUTS       vault'        deal token +1, obligation CLOSED, outstanding -A
              fee outputs   only for D4/D5
              backup        only for D5, propositionBytes matching the signed recipient hash
              miner fee / builder change
```

D3 returns all collateral and deal ERG. D4 returns collateral minus `successFee` and deal ERG minus four fee-output ERG allocations. D5 distributes all collateral between backup and fees and returns deal ERG minus five allocations.

### 10.5 Global invariants

1. **No over-signing.** Commit requires a sequential nonce and a unique deals-tree insertion, sufficient vault collateral, and `outstanding + A < backing`. Since `dealId` commits to the vault id and nonce, the sequential nonce also prevents deal-id reuse. The strict inequality is equivalent to retaining positive vault collateral after commitment.
2. **One active box per deal.** One deal token leaves the vault per commitment and returns only on a final merge. A second merge has neither an active obligation nor an unspent deal box.
3. **No redirected user payout.** D5 hashes the backup output's actual proposition bytes and compares the result with the signed recipient hash in R5.
4. **No attestation reuse by duplication.** Exactly nine strictly increasing operator indices are required. Reordering or repeating an index fails.
5. **No duplicate payment dispute.** Pool tree membership and the two deal dispute flags allow at most one source and one destination dispute. Shared source/destination pools use the same tree key and an authenticated lookup for the second role.
6. **No vote duplication or aggregation ambiguity.** A permit writes only its registered empty slot. A final `PAID` result names one digest with at least nine identical votes; `NOT_PAID` proves no such digest exists.
7. **No foreign report substitution.** A report must match pool id, dispute-token id, deal id, origin deal-box id, and source/destination report kind.
8. **Quota always closes with the deal.** Every terminal deal action spends the vault, returns the deal token, marks exactly one obligation closed, and subtracts exactly `A` from outstanding.
9. **A frozen vault cannot acquire obligations.** V0 fails after equivocation; existing deals retain all report and settlement paths.
10. **Withdrawal cannot strand active collateral.** Final withdrawal requires the withdrawal delay, zero outstanding, and the complete deal-token supply. New commitments stop after the one-day grace even though final withdrawal waits one week.
11. **Pool membership is fixed at formation.** No join, key rotation, stake exit, fee-recipient update, or threshold update action exists at formedCount 16.
12. **Reports outlive their active deal.** One-month dispute cleanup requires an AVL proof that the corresponding obligation is closed, so cleanup cannot strand an active deal by deleting its only report.
13. **Token conservation is additional, not sufficient.** Ergo consensus prevents token creation from nothing; the action conditions above are still required to prevent burning, misrouting, or associating authentic tokens with forged registers.

## 11. Implementation boundary cases

These cases are the minimum behavior matrix for subsequent ErgoScript/Kotlin tests. They are specification cases, not tests already executed.

### 11.1 Encoding, signatures, and commitment

1. Re-encode the canonical example terms byte-for-byte and verify `dealId`; reject a trailing byte, non-minimal or negative length, negative chain identifier/nonce/timestamp, a recipient hash that is not exactly 32 bytes, a negative amount, and amount `2^63` or greater.
2. Accept nonce 0 in a fresh vault; reject nonce 1 in that vault and reject nonce 0 again after commitment.
3. Reject a repeated or descending attestation index, eight signatures, a signature over different terms, an operator key from another pool, and a tracker with an empty operator slot.
4. Reject commitment when `A >= V`, when only one deal token remains at vault `tokens(2)`, when an AVL key already exists, when the recreated vault's outstanding amount is wrong, or when the deal token is sent anywhere other than the deal output. Accept `A == V-1` and verify that exactly one raw collateral unit remains at vault `tokens(1)` and at least one deal token remains at `tokens(2)`.
5. Accept commitment at exactly `R7 + WITHDRAWAL_COMMIT_GRACE` with valid evidence; reject it one block later and at any height after `FROZEN` is set.
6. Freeze on two different deal ids with the same vault/nonce, two valid service signatures, and one valid stamp. Reject evidence with identical deal ids, different nonces, one missing service signature, or an invalid stamp.

### 11.2 Claims, disputes, and reports

7. Reject D1 before `H0+60`; accept it at `H0+60` with the vault owner signature and reject it without that signature.
8. Reject a source dispute at `H0+119`; accept at `H0+120` and `H0+360`; reject at `H0+361`.
9. Reject no-deal merge at `H0+360`, even if the four-hour claim delay has elapsed. At `H0+361`, require both the claim delay and a finalized `NOT_PAID` result whenever a source dispute exists.
10. Reject a second source dispute. For a shared source/destination pool, accept the destination dispute only with a lookup of the original tree mapping and the destination flag unset.
11. Reject a destination dispute in `ACTIVE`, after `stateHeight+180`, or with the source pool's report kind.
12. Accept a source `PAID` report only when its deal id, origin id, pool id, token id, and report kind all match. Changing any one field must fail.
13. Reject a second vote in one slot, a vote from the wrong permit key, and a vote after the voting deadline.
14. Reject `PAID` with eight matching votes; accept with nine, including finalization after the voting deadline. Reject `NOT_PAID` before the deadline or when any digest has nine votes.
15. Reject user payout at exactly `stateHeight+180`; accept at `stateHeight+181` when no destination dispute exists. If one exists, reject payout while it is pending and accept only with finalized `NOT_PAID`. In every accepted case, verify that the vault retains its existing positive collateral at `tokens(1)`, including a vault with only one raw unit.
16. Accept service-favored merge only in `USER_PAID` with an authentic final destination `PAID` report.

### 11.3 Fees and conservation

17. With `A=10000`, each 5-bps fee is 5 units, each 20-bps fee is 20, and the 10-bps UI dispute fee is 10. Service merge returns 9,980 units to the vault. User payout sends 9,945 units to backup and 55 units total to fee outputs.
18. With `A=19999`, independent rounding gives 9 units for each 5-bps output, 39 for each 20-bps output, and 19 for the 10-bps output. User backup receives `19999-39-39-9-19 = 19893`.
19. Use a near-`Long` limit test vector to show that fee multiplication does not overflow and that no rounded fee or total can exceed `A`.
20. On no-deal merge, require zero fee outputs from protocol funds, all `A` collateral returned, and outstanding reduced by exactly `A`.
21. Replace `backupRecipientHash`, a pool fee recipient, `uiRecipientHash`, a fee amount, or a fee-output ERG allocation in an otherwise valid settlement; every substitution must fail.
22. Attempt to satisfy two vault inputs with one recreated vault output, or two deal inputs with one settlement; both must fail the unique-input and lineage conditions.

### 11.4 Pool lifecycle and withdrawal

23. Admit the first operator without prior approvals; for every later admission require all existing operators and the new key. Reject duplicate keys and a non-empty slot.
24. Before formation, allow permit exit only with the leaving key and every other operator. At formedCount 16, reject admission, exit, key rotation, and collateral withdrawal.
25. Reject dispute cleanup while pending, while the obligation is active or missing, at exactly `createdHeight+21600`, or if token/ERG does not return to the tracker; accept a finalized dispute one block later with a valid closed-obligation proof.
26. Reject dispute-token burn before `createdHeight+788400`; accept it afterward and ensure no output carries the token.
27. Reject top-up after announcement and any action that clears or moves R7 other than final withdrawal.
28. Reject final withdrawal at exactly `R7+5040`, with a missing deal token, or with positive outstanding. Accept at `R7+5041` with owner signature, full deal-token supply, and zero outstanding.

## 12. Clarifications and limits

### 12.1 Deliberate clarifications of the narrative draft

- **Timing.** The no-deal timeout waits for the 12-hour dispute window as well as any four-hour claim delay. This removes the draft's race between an early service claim and a later permitted dispute.
- **Fees.** All listed pool and UI fees are consensus-enforced in the collateral token. The signed terms therefore include `uiRecipientHash` and an explicit `securedAmount`; pool recipients come from immutable trackers.
- **Attestation roles.** Attestation remains a separate role with its own 9-of-16 stamp, but its pool id may equal a payment pool id. Source and destination payment pools may also be the same; the tree lookup rule supports the second dispute.
- **Dispute claims.** Votes carry event digests rather than voting on a digest chosen by the dispute opener. A malicious opener therefore cannot consume the only dispute slot with a worthless claim.
- **Reporting path.** V1 uses the same authenticated report boxes for optimistic and contested settlement. A service-favored successful merge therefore needs source and destination `PAID` reports, even when the parties do not consider the swap disputed. A lighter direct-quorum attestation path is a possible later optimization, not part of this specification.
- **Pool unlock.** Pre-formation exit uses unanimous approval; after formation there is no operator or stake unlock path.
- **Collateral.** V1 has one fungible Ergo token per vault and keeps a strictly positive amount at vault `tokens(1)` until final withdrawal. Commitment therefore requires `A < V`, leaving at least one raw unit outside active deals. ERG-as-collateral and multi-collateral vaults need a later specification version.
- **Token layout.** Vault NFT, collateral, and deal-token ids are read from fixed positions `tokens(0)`, `tokens(1)`, and `tokens(2)`. Commitment leaves at least one deal token in the vault, so v1 permits at most `MAX_DEALS-1` simultaneously active deals.
- **Deal identity.** The first-dispute input box id is the stable origin lineage id. It is assigned on recreation, avoiding an impossible self-id commitment in the initial deal output.

### 12.2 Relationship to the existing vault template

`contracts/src/main/ergoscript/vault.es` is a generic template, not yet an implementation of this specification. Its R4/R7 allocation is reused, but Rosen tightens two core branches:

1. generic top-up remains live after announcement; Rosen V1 forbids it;
2. generic complete withdrawal checks only owner signature and delay; Rosen V7 additionally requires zero outstanding and all deal tokens.

Consequently, implementing Rosen requires corresponding core-script changes, not only a `BUSINESS_LOGIC` substitution. Application registers must also remain densely allocated and preserved as specified here.

### 12.3 Off-chain duties and residual trust

- Payment pools validate foreign transaction inclusion, confirmations, recipient, amount, event uniqueness, reorg policy, and any AML/taint policy. None of these facts is independently proven by these Ergo contracts.
- Source `NOT_PAID` after an inconclusive vote favors the service; destination timeout/`NOT_PAID` favors the user. Pool liveness and honest quorum assumptions are therefore safety-critical.
- `signedAt` is informational. On-chain windows start at commitment and report-application heights, not at a foreign timestamp.
- Height durations use the nominal two-minute Ergo block interval; real elapsed time can differ.
- One-month dispute cleanup requires the deal's closed-obligation proof. If final withdrawal has already destroyed the vault, that proof is unavailable and the dispute persists until the three-year burn path.
- UI negotiation, quote splitting, backup-key generation, Nostr transport, and external chain/asset registries are outside this contract specification.

### 12.4 Implementation work still required

This document fixes semantics, not a compiled ErgoScript implementation. Before deployment, the implementer must compile every stage under the selected sigma-state version, prove the 4096-byte proposition/box limits and execution costs, and execute the matrix in §11 with prover/interpreter round trips. The nine-Schnorr commitment path and the candidate-counting `NOT_PAID` path deserve particular size/cost scrutiny. Any optimization that changes a register, signature, report, or action rule must update this specification rather than silently weakening it.

Reference material: `seed/rosen-intents-draft-2.md`, `contracts/src/main/ergoscript/vault.es`, `monero-oracle.md`, `ergo-intents-crosschain.md`, and EIP-0006.

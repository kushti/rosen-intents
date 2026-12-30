# Oracle pool contract states and transitions

The diagram is derived from the ErgoScript sources in `contracts/src/main/ergoscript`:

- `rosen_pool.es` — tracker core
- `rosen_pool_admit_operator.es` — `AdmitOperator`
- `rosen_pool_dissolve.es` — `DissolvePool`
- `rosen_permit.es` — operator permit and `Vote`
- `rosen_dispute.es` — dispute `Vote`, finalization, `CloseDispute`, and `Burn`
- `rosen_deal_open_dispute.es` — pool `CreateDispute` paired with `OpenDispute`
- `rosen_deal_source_report.es`, `rosen_deal_no_deal_merge.es`,
  `rosen_deal_service_merge.es`, `rosen_deal_user_payout.es` — pool
  `CloseDispute` paired with deal settlement actions

![Rosen oracle pool contract states and transitions](oracle-pool-state-machine.svg)

## Pool tracker

`rosen_pool.es` has two states, distinguished by `R6(0)`:

| State | Condition | Allowed transitions |
|---|---|---|
| `FORMING` | `0 <= formedCount < 8` | `AdmitOperator` only |
| `FORMED` | `formedCount == 8` | `CreateDispute`, `CloseDispute`, `DissolvePool` |
| `DISSOLVED` | Pool NFT and permits destroyed by a confirmed `DissolvePool` | Terminal; indexed as a dissolved pool id |

`CreatePool` is deployment genesis, not an action of the tracker script. Pool
action codes are `0 = AdmitOperator`, `1 = CreateDispute`,
`2 = CloseDispute`, and `3 = DissolvePool`; unknown codes and the retired
`TopUp` code `4` fail. Membership replacement and post-formation admission
remain impossible.

### AdmitOperator — `FORMING → FORMING` (or `FORMING → FORMED` on the eighth)

- Inputs: tracker at `INPUTS(0)`, action at `INPUTS(2)` carrying the
  `AdmitOperator` NFT.
- Selects an empty `R4` slot and a unique 33-byte operator key. Every existing
  key signs, and the new key signs through `proveDlog`.
- Moves one operator token from tracker `tokens(2)` into a new permit, along
  with exactly `operatorRsnStake` RSN and
  `PERMIT_MIN_NANOERG + operatorErgStake` nanoERG.
- Updates only the selected `R4` slot, `R6(0)` and the operator-token balance.
  When the eighth operator is admitted, the tracker's operator-token entry is
  removed and `formedCount` becomes `8`.
- The permit is created with `R4 = owner key`, `R5 = pool NFT`,
  `R6 = operator index`, `R7 = creation height`.

### DissolvePool — `FORMED → DISSOLVED`

- Inputs: tracker at `INPUTS(0)`, fee/change input at `INPUTS(1)`, the dissolve
  action at `INPUTS(2)`, and all eight current permits in operator-index order
  at `INPUTS(3..10)`. Exactly 11 inputs are required.
- Five sorted, distinct operator indices sign
  `"RPD1" || poolNftId || trackerBoxId`. Context var 0 is pool action selector
  `30`, var 1 is the index collection, and var 2 is the signature collection.
- Outputs `0..7` return each permit's exact ERG and RSN stake to its registered
  owner's P2PK script. Output 8 returns the tracker ERG to the tracker R7
  recipient without tokens. The dissolve action NFT may be burned or kept in
  one output at its original script with the same full token collection and
  at least its input ERG. Fee change and miner-fee outputs may follow.
- The pool NFT, all eight operator tokens, and the tracker's remaining dispute
  tokens are burned. No output may contain any of those token ids.
- A confirmed valid transition removes the active pool and permits from the
  indexer and persists a terminal dissolved-pool marker. The reference factory
  burns the dissolve action NFT, so the indexer retires it. Reusing an exact
  recreated action is not yet a tracked multi-pool lifecycle. Snapshots and
  reorg replay restore the marker with chain state.

Dissolution does not prove that all deals or disputes are settled. Remaining
disputes cannot receive new votes after their permits are destroyed; their
existing finalization and delayed burn paths remain governed by
`rosen_dispute.es`.

## Operator permit

The permit has no stored state register. Its lifecycle phase is derived from the
pool tracker in its data-input:

| Derived state | Condition | Allowed transition |
|---|---|---|
| `PRE_FORMATION_ACTIVE` / issued | Pool is still `FORMING` | None |
| `LOCKED_ACTIVE` | Pool is `FORMED` | `Vote` (code `0`), or pool `DissolvePool` |
| `DISSOLVED` | Permit spent by valid pool `DissolvePool` | Terminal; ERG/RSN refunded to owner |

- `Vote` spends the permit at `INPUTS(1)` together with a `PENDING` dispute at
  `INPUTS(0)` and a `FORMED` tracker as data-input `0`.
- The permit is recreated identically: script, value, tokens, and `R4`–`R7` are
  preserved. The owner must sign, and the tracker's key at the permit index must
  match the permit owner key.
- The eighth admission creates its permit atomically with the formed tracker, so
  that permit is born in the voting-enabled/locked phase.
- `DissolvePool` spends every permit through the guarded dissolve branch. The
  permit authenticates the dissolve NFT at `INPUTS(2)`; the dissolve action
  validates the full transition and exact owner refund. There is no unilateral
  refund, transfer, or other exit path.

## Dispute

`result = R6(3)` takes `0 = PENDING`, `1 = PAID`, or `2 = NOT_PAID`.
`CONSUMED` and `BURNED` are terminal outcomes in which the dispute box is
destroyed rather than recreated.

| Transition | Code | Authorization and conditions | Effect |
|---|---:|---|---|
| OpenDispute / pool `CreateDispute` → `PENDING` | pool `1` | `FORMED` selected pool; deal action plus vault data-input; valid insert or matching lookup in tracker `R5` | One dispute token and `DISPUTE_MIN_NANOERG` move from deal/tracker into a new dispute with `result = 0`, empty `R8` and `R9`, `votingDeadline = createdHeight + 180` |
| `Vote`: `PENDING → PENDING` | `0` | Permit `Vote`; `HEIGHT <= votingDeadline`; slot empty; 32-byte digest; result must be `0` | Fills one `R8` slot; recreates permit unchanged; all other dispute fields preserved |
| `FinalizePaid`: `PENDING → PAID` | `1` | Permissionless; result `0`; a 32-byte digest has at least five matching `R8` votes; no deadline gate | Sets result `1`, `finalHeight = HEIGHT`, and `R9 = winning digest` |
| `FinalizeNotPaid`: `PENDING → NOT_PAID` | `2` | Permissionless; result `0`; `HEIGHT > votingDeadline`; no candidate digest has five votes | Sets result `2`, `finalHeight = HEIGHT`, leaves `R9` empty |
| `CloseDispute`: `PAID`/`NOT_PAID → CONSUMED` | `3` (dispute) / pool `2` | Paired deal settlement action at `INPUTS(2)`, tracker at `INPUTS(3)`, finalized dispute at `INPUTS(4)`; action NFT selects required report kind and result | Destroys the dispute; returns its ERG and one dispute token to the tracker, preserving tracker `R4`–`R9` |
| `Burn`: `PENDING`/`PAID`/`NOT_PAID → BURNED` | `4` | Permissionless; `HEIGHT > createdHeight + 788400`; every output is tokenless | Destroys the dispute box, burns the dispute token, releases ERG to tokenless outputs |

`CloseDispute` pairing by action NFT:

| Deal action NFT | Report kind | Required dispute result |
|---|---|---|
| `SOURCE_REPORT_ACTION_NFT` | source (`0`) | `PAID` |
| `NO_DEAL_MERGE_ACTION_NFT` | source (`0`) | `NOT_PAID` |
| `SERVICE_MERGE_ACTION_NFT` | destination (`1`) | `PAID` |
| `USER_PAYOUT_ACTION_NFT` | destination (`1`) | `NOT_PAID` |

Once a dispute is `PAID` or `NOT_PAID`, voting and finalization fail because both
require `result = 0`. An unconsumed finalized dispute can still be burned after
the burn delay. `Burn` has no tracker or data-input requirement. `CloseDispute`
does not alter the tracker's dispute AVL tree (`R5`).

## Authentication and context notes

- Every pool/deal action spends a persistent action box at `INPUTS(2)` and
  recreates it with the same script and NFT. `Vote`, finalization, and `Burn`
  use no action box.
- Each spent input has its own context extension; var `0` is
  `actionCode * 10 + outputIndex`. Action codes are per contract.
- Pool tracker core position is `INPUTS(0)` for `AdmitOperator` and
  `DissolvePool`, and `INPUTS(3)` for `CreateDispute` / `CloseDispute`.
- Off-chain tracking recognizes only exact deployment genesis and confirmed
  contract actions. A permit is tracked only from a tracked `AdmitOperator`; a
  pool becomes tracked as `FORMED` only after eight tracked admissions with zero
  operator tokens in the tracker. A valid `DissolvePool` leaves a persistent
  terminal marker instead of an active tracker.

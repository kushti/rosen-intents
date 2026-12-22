# Rosen further testing plan

## Current baseline

Verified locally:

- every Commit, report, dispute, merge, payout, and burn contract path;
- encrypted pre-deal flow through direct source/destination settlement;
- relay failure, duplicate delivery, reconnect, and stored-event replay;
- PostgreSQL reservations, watch/trace persistence, concurrent reservation battles, and restart recovery;
- Monero inclusion-reorg rejection and dependent-settlement blocking;
- AppKit JSON/sigma-byte round trips and real prover signatures;
- disabled vault actions 1 and 5 rejecting arbitrary draining;
- owner-signed withdrawal announcement and delayed completion, including open-deal abandonment, negative mutations, and snapshot recovery;
- pool/vault genesis schemas and pool admission through the real interpreter and AppKit prover;
- descriptor validation and cost reports for 38, 48, 52, and 57 transactions.

The full Gradle suite and Monero vectors pass. No funded Ergo deployment, live node confirmation, public-relay deployment, or real XMR payment has been executed.

## Phase 1 — finish deployment dry runs

Before using funds, complete the operational pieces that are currently library-level:

1. Add an explicit transaction preview/runner for every `RosenDeploymentFactory` and `RosenTransactionFactory` action.
2. Support asset issuance with one asset per transaction and derive descriptor token ids from actual funding inputs.
3. Print unsigned/signed transaction JSON, transaction id, inputs, outputs, recipients, token amounts, context extensions, miner fee, and current height.
4. Verify each transaction locally through the interpreter and AppKit before offering it for broadcast.
5. Require an explicit `--broadcast` flag and an approved descriptor/transaction hash. Do not add automatic blind rebroadcast.
6. Implement node-only reconstruction of pools, permits, action boxes, vaults, deals, and disputes. Compare that state with `RosenIndexer` after every dry run.
7. Add a restart test between SourceReport and ServiceMerge proving no duplicate watch, nonce, txid reservation, signature, or transaction.

Acceptance criteria:

- the complete 38-transaction Stage 1 can be generated as a linked dry-run plan without placeholders;
- every input is unspent and every output matches the approved descriptor;
- costs and sealed balances reconcile before the first broadcast;
- node-only state reconstruction matches the local indexer after a simulated restart.

## Phase 2 — mainnet deployment and direct synthetic-evidence deal

### Prerequisites

- synced mainnet Ergo node with address/token indexes and block version at least 4;
- two independent Nostr relay paths;
- encrypted funding, vault-owner, and operator keystores stored outside the repository;
- valueless test collateral and capped ERG/RSN amounts;
- descriptor with `dealCount=1`, `evidenceMode=synthetic`, zero XMR caps, and approved sealed residue;
- exact cost approval: 38 transactions, 0.038 ERG miner fees, sixteen locked stakes, and sealed vault value.

### Execution

1. Run `prepare` and `verify-node`; record descriptor hash and node height.
2. Deploy Pool A as attestation/source and Pool B as destination:
   - six pool-asset mints and two confirmed genesis transactions;
   - sixteen confirmed admissions.
3. Reconstruct both pools from the node. Require `formedCount=8`, zero tracker operator tokens, and eight current permits per pool.
4. Deploy the sealed vault with valueless collateral and enough ERG for one deal reserve. Reconstruct and verify `lastNonce=-1`, zero outstanding, and no child deals.
5. Execute one direct deal:
   - canonical terms and five encrypted pre-deal stamps;
   - confirmed Commit and node-derived deal/vault state;
   - scripted Monero daemon transaction, inclusion header, confirmations, and wallet result;
   - real `RosenMoneroPipeline` and five genuine Pool A signatures;
   - confirmed SourceReport;
   - scripted destination evidence and five genuine Pool B signatures;
   - confirmed ServiceMerge.
6. Restart the verifier/indexer between source and destination and recover from PostgreSQL/node state.
7. Verify actual pool/UI fee outputs, vault collateral return, deal-token return, zero outstanding for the deal, and closed deal state.

### Stage 1 acceptance evidence

- every Ergo transaction id, box id, height, and confirmation count;
- both FORMED pool snapshots and all sixteen permits;
- vault/deal snapshots after Commit, SourceReport, and ServiceMerge;
- Nostr event ids and relay endpoints;
- redacted JSONL traces and HTML with the actual Ergo transaction ids;
- synthetic txids clearly labeled as synthetic;
- actual miner fees, locked stakes, sealed residue, and final wallet balances.

Stage 1 proves mainnet deployment, real operator signatures, contract acceptance, recipients, token transitions, and recovery. It does not prove a real Monero transfer, wallet proof, live confirmation, or cross-chain economic correctness.

Stop immediately on version/descriptor mismatch, unexpected cost/output, missing quorum, node/indexer disagreement, evidence-affecting reorg, or use of vault action codes other than Commit and final settlement.

## Phase 3 — real Monero payment and dispute matrix

Run only after Phase 2 reconciles.

### Prerequisites

- `evidenceMode=real` and positive capped XMR amounts;
- synchronized Monero daemon and wallet RPC supporting `check_tx_proof`;
- fresh source/destination subaddresses;
- confirmed proof availability from the sending wallet;
- real-payment watch and reorg monitoring.

### Deal 0 repeated with real payments

1. Make capped source and destination Monero payments.
2. Obtain real `check_tx_proof` results and wait the configured Monero confirmations.
3. Complete SourceReport and ServiceMerge with the same node/state assertions as Phase 2.
4. Verify wrong address, underpayment, wrong message, and unconfirmed payment are rejected off-chain without an Ergo transaction.

### Deal 1 — source PAID dispute

1. Commit and make the source Monero payment without a direct SourceReport.
2. After approximately 120 Ergo blocks, open the source dispute with the actual AVL proof.
3. Collect five Pool A votes for the same digest, finalize PAID, and execute SourceDisputeReport.
4. Complete destination settlement and verify dispute-token/ERG refund.

### Deal 2 — source NOT_PAID refund

1. Commit and open a source dispute after the opening delay.
2. Without a quorum, finalize NOT_PAID after 180 blocks.
3. After 360 blocks, execute NoDealMerge with dispute consumption.
4. Verify all reserved test collateral, the deal token, and deal ERG return to the vault.

### Deal 3 — destination NOT_PAID backup payout

1. Commit and complete direct SourceReport.
2. Open a destination dispute before the service deadline.
3. Finalize NOT_PAID after the voting period without a quorum.
4. After the service deadline, execute UserPayout with dispute consumption.
5. Verify exact source, destination, attestation, UI, and backup outputs and destination tracker refund.

The full four-deal matrix uses 57 transactions and approximately 0.057 ERG miner fees. Allow roughly four hours for the source opening window, six hours for destination NOT_PAID, and twelve hours for source NOT_PAID, plus payment/confirmation delays.

## Phase 4 — public interoperability and failure testing

After the contract matrix succeeds:

1. Run two independent relay deployments, including at least one standard public Nostr relay if it accepts the custom event kinds.
2. Verify NIP-42 authentication, NIP-44/NIP-59 private messages, replay, duplicate suppression, reconnect, and out-of-order delivery.
3. Stop one relay and confirm quorum completion through the other. Restart it and verify deterministic replay without duplicate settlement.
4. Restart every operator independently against shared PostgreSQL and verify idempotent reservations and signatures.
5. Run concurrent nonce/txid battles across independent operator processes and require exactly one conflicting winner.
6. Exercise stale Monero evidence before quorum collection and after SourceReport; dependent settlement must stop.
7. Kill the client after broadcast but before confirmation and verify recovery checks the original transaction instead of submitting another.
8. Run the complete trace review for every failure, ensuring expected `ERROR` observations have no subsequent successful chain completion.

Record any public-relay incompatibility separately from protocol failures. Do not treat a relay vendor rejection as an Ergo contract failure.

## Phase 5 — acceptance review and remaining boundaries

Review and publish a redacted evidence bundle containing:

- public descriptor, script hashes, evidence mode, and deal count;
- all Ergo and Nostr identifiers and node-derived state snapshots;
- real Monero proof outcomes and confirmation heights in the restricted evidence location;
- correlated traces for every scenario;
- exact ERG/RSN/collateral/XMR costs and final balances;
- restart, relay failure, stale-evidence, and node-recovery results.

Remaining boundaries for this canary:

- vault action codes 1 and 5 remain disabled;
- withdrawal actions 6 and 7 are interpreter/AppKit-tested but excluded from the live canary;
- sealed vault residue for this run and irreversibly locked pool stakes are accepted test costs;
- dispute burn remains interpreter-only because its delay is approximately three years;
- mainnet reorg behavior is monitored rather than intentionally induced;
- valuable production collateral and production deployment approval are outside this test.

The canary is complete only when Phases 2–4 reconcile with node evidence and no unexplained balance or trace discrepancy remains.

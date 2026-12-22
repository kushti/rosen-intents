# Rosen mainnet canary runbook

## Scope and value policy

This is a manual mainnet test of two pools, one vault, and up to four sequential deals, split into two stages:

1. Stage 1 deploys the pools/vault and executes one direct deal with clearly labeled synthetic Monero evidence. No XMR payment or dispute is required.
2. Stage 2 repeats direct settlement with real XMR payments, then exercises PAID and NOT_PAID disputes.

Vault TopUp and Freeze are disabled. AnnounceWithdrawal and CompleteWithdrawal are contract-supported and interpreter/AppKit-tested but excluded from this live canary; only Commit and final settlement actions are broadcast.

Use valueless test collateral and capped ERG/RSN amounts. Expect sixteen pool stakes to stay locked unless a pool is explicitly dissolved by five of its eight operators. The run treats the remaining vault balance as sealed residue and does not exercise owner withdrawal. XMR is required only for Stage 2.

## 1. Local acceptance gate

```bash
cd /home/kushti/ergo/intents
export JAVA_HOME="$HOME/.local/opt/jdk-17.0.20.1+1"
./gradlew test
python3 scripts/monero_vectors.py --check
```

Required contract checks include rejection of vault action codes 1 and 5, owner-signed announcement/completion with negative withdrawal mutations, and every Commit/settlement path. Deployment checks include real pool admission through the interpreter and AppKit prover.

## 2. Prepare the public descriptor

Generate a template only as a starting point:

```bash
./gradlew :rosen-offchain:run \
  --args='template --output /home/kushti/ergo/intents/rosen-offchain/build/canary/descriptor.json'
```

Replace every placeholder with the selected mainnet deployment values:

- deployment id, funding address, script hashes, and seven unique action NFT ids;
- two distinct pool NFT/dispute/operator token triples and fee recipients;
- pilot RSN id and capped operator stakes;
- valueless collateral id, vault NFT, deal-token id, capped amounts, owner key, and recipients;
- maximum miner-fee, locked-stake, sealed-vault, and Monero caps;
- `dealCount=1` and `evidenceMode=synthetic` for Stage 1; use `dealCount=4` and `evidenceMode=real` for the full Stage 2 matrix. Synthetic mode permits zero XMR caps and must be clearly marked in every evidence export.

Token ids are not arbitrary in a real deployment. Derive them from the actual issuance inputs and update the descriptor after each mint. The deployment factory consumes already minted assets. Use one asset issuance per transaction rather than relying on multi-asset minting behavior.

Compute and review the complete cost report:

```bash
./gradlew :rosen-offchain:run \
  --args='prepare --descriptor /home/kushti/ergo/intents/rosen-offchain/build/canary/descriptor.json'
```

The report includes:

- the selected evidence mode and deal count;
- 38 transactions and 0.038 ERG miner fees for Stage 1, or 57 transactions and 0.057 ERG for the full matrix, at 0.001 ERG each;
- sixteen locked ERG/RSN permit stakes;
- sealed vault ERG and test collateral.

Transaction prefixes are 38, 48, 52, and 57 transactions for one through four deals. The full 57 comprise:

- 19 setup transactions: six pool-asset mints, two pool genesis transactions, seven action-NFT/action-box transactions, three vault-asset mints, and one vault genesis;
- 16 operator admissions;
- 22 transactions across the four deals.

Stage 1 includes only Commit, SourceReport, and ServiceMerge after the 35 setup/admission transactions. Stop if any cap is exceeded. Record the approved descriptor hash before broadcasting.

## 3. Verify the node and activation

Use a synced mainnet node with address and token box indexes enabled. Broadcast is always through the node; an explorer is optional.

```bash
./gradlew :rosen-offchain:run \
  --args='verify-node --descriptor /home/kushti/ergo/intents/rosen-offchain/build/canary/descriptor.json --node-url https://your-mainnet-node'
```

The check requires mainnet network, block version at least 4 for activated version 3, current height, and working token/address box indexes. Stage 1 uses scripted Monero RPC responses and does not require XMR or a live Monero node. Before Stage 2, verify the Monero daemon and wallet RPC are synchronized and support `check_tx_proof`.

Do not broadcast if the node rejects V6 validation or reports a different network.

## 4. Deploy Pool A and Pool B

Pool A serves attestation and source roles. Pool B serves destination.

For each pool:

1. Issue the pool NFT, dispute tokens, and eight operator tokens in separate transactions.
2. Use `RosenDeploymentFactory.poolGenesis` with the minted assets to create the tracker:
   - eight empty key slots and an empty dispute tree;
   - `formedCount=0`, quorum 5, voting period 180;
   - approved stake parameters, fee recipient, RSN id, and token-id registers.
3. Confirm the tracker on-chain and reconstruct it from the node. Reject directly formed or mismatched boxes.
4. Use `RosenDeploymentFactory.admitOperator` for indices 0–7. Each transaction has tracker, permit-funding, and action inputs, with tracker/permit/action outputs. Confirm before the next admission.
5. After the eighth admission, require `formedCount=8`, zero tracker operator tokens, and eight current permits reconstructed from the node.

Permit stake remains locked unless five of the eight registered operators explicitly approve DissolvePool. There is no unilateral exit path.

## 5. Deploy the vault

After Pool A is FORMED:

1. Issue valueless test collateral, the vault NFT, and at least six deal tokens in separate transactions.
2. Use `RosenDeploymentFactory.vaultGenesis` with:
   - fixed `(vault NFT, collateral, deal token)` positions;
   - owner group element, empty deals tree, `lastNonce=-1`, `R7=0`, `R8=[0,0]`;
   - Pool A as attestation pool;
   - enough ERG for one deal reserve while preserving the vault minimum.
3. Confirm and reconstruct the vault. Require zero outstanding and no child deals.
4. Record the test collateral and ERG expected to remain sealed during this run. Broadcast only vault Commit and final settlement actions.

## 6. Stage 1 — direct settlement with synthetic Monero evidence

Use `dealCount=1` and `evidenceMode=synthetic`. No one opens a dispute and no XMR payment is made.

1. Obtain the vault service signature and five encrypted pre-deal stamps.
2. Broadcast Commit and verify the vault AVL/nonce/outstanding state and new deal from the node.
3. Script the Monero daemon transaction, inclusion header, confirmation count, and successful wallet proof result. Run the real `RosenMoneroPipeline` so Pool A produces genuine signatures over the synthetic event digest.
4. Collect five Pool A stamps and broadcast SourceReport.
5. Script destination evidence, collect five genuine Pool B signatures, and broadcast ServiceMerge.
6. Verify pool/UI fees, vault collateral return, deal-token return, and closed deal state.

Record the synthetic txids and `evidenceMode=synthetic` in the evidence bundle. This stage proves Ergo deployment, signatures, transaction shapes, recipients, and state transitions. It does not prove a real Monero transfer, wallet proof, live confirmation, or cross-chain economic correctness.

Restart the verifier and indexer between source and destination. Recover watches from PostgreSQL and chain state from the node before continuing.

## 7. Stage 2 — real payments and disputes

After Stage 1 reconciles, switch to `evidenceMode=real`, configure positive XMR caps, and verify synchronized Monero daemon/wallet RPC.

Repeat Deal 0 with real capped source and destination payments, real `check_tx_proof`, and the configured Monero confirmation policy. Then execute the remaining deals using the next vault nonces and distinct deal ids.

### Deal 1 — source PAID dispute

1. Commit and make the source Monero payment without a direct SourceReport.
2. After approximately 120 blocks, broadcast OpenDispute with the actual AVL insert proof.
3. Collect five Pool A permit votes for the same digest, finalize PAID, and broadcast SourceDisputeReport.
4. Complete destination payment and ServiceMerge.
5. Verify the dispute token and ERG return to Pool A.

### Deal 2 — source NOT_PAID refund

1. Commit and open a source dispute after the opening delay.
2. Without a quorum, finalize NOT_PAID after the 180-block voting period.
3. After the 360-block no-deal expiry, broadcast NoDealMerge with dispute consumption.
4. Verify all reserved test collateral, the deal token, and deal ERG return to the vault.

### Deal 3 — destination NOT_PAID backup payout

1. Commit and complete direct SourceReport.
2. Open a destination dispute before the service deadline.
3. Finalize NOT_PAID after the voting period without a quorum.
4. After the service deadline, broadcast UserPayout with dispute consumption.
5. Verify exact source, destination, attestation, UI, and backup outputs and the destination tracker refund.

At nominal two-minute blocks, allow four hours for the source opening window, six hours for destination NOT_PAID, and twelve hours for source NOT_PAID. No seven-day withdrawal wait is needed. Delayed owner withdrawal is tested separately, including the abandonment case where any deals left open become permanently stranded.

## 8. Optional pool dissolution

Dissolution is outside the standard deal matrix and adds one transaction and 0.001 ERG per dissolved pool. Use it only after reviewing active deals and disputes. Five operators sign the exact current tracker with `"RPD1" || poolNftId || trackerBoxId`; one operator then prepares and broadcasts the transaction.

For the basis deployment driver:

```bash
./gradlew :rosen-operator:basisDeploy \
  --args='dissolve <node-url> <api-key> <output-directory>'
```

The driver records the signed transaction id and canonical request before broadcasting. A rerun reconciles that transaction and verifies all eight owner refunds, the tracker residual, and absence of pool/operator/dispute tokens. It does not rebuild after a timeout. Remaining disputes cannot receive new votes after dissolution; their existing finalization and delayed burn rules continue to apply.

## 9. Reconcile and export evidence

Finish with zero outstanding for every executed deal and all deal tokens returned. Record sealed vault value and locked pool stakes explicitly.

Export:

- public descriptor, evidence mode, deal count, and script hashes;
- every Ergo transaction id, box id, height, and confirmation count;
- Nostr event ids and relay endpoints;
- correlated JSONL traces and HTML;
- node-derived pool/vault/deal snapshots after each stage;
- actual miner fees, locked stakes, sealed vault residue, XMR amounts, and final wallet balances.

Keep Monero txids and proofs only in the restricted evidence location. Public logs and trace exports must remain redacted. Clearly label every synthetic txid as synthetic; never present it as a real payment.

## Abort conditions

Stop before the next broadcast on any of these:

- network/activation/descriptor/script-hash mismatch;
- unexpected transaction id, recipient, output value, token amount, or cost;
- missing valid quorum, invalid Monero proof, or insufficient confirmations;
- node/indexer disagreement or an evidence-affecting reorg;
- accidental use of vault actions other than Commit and final settlement.

Do not blindly rebroadcast after a timeout. Check the node for the original transaction first.

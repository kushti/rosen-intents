# AGENTS.md

## Project overview

Rosen Intents implements cross-chain swaps secured by Ergo collateral vaults and 5-of-8 federated oracle pools. The repository contains Kotlin/JVM off-chain software, ErgoScript contracts, blockchain evidence connectors, deployment drivers, and operator monitoring/control services.

The ErgoScript sources and real interpreter/prover tests are authoritative for protocol behavior. Keep Kotlin transaction builders and indexers consistent with those contracts.

## Terminology

- **Vault**: the on-chain Ergo contract and its current box/state.
- **Swap service**: the market-maker service operating one or more vaults and coordinating deals. Use **service** as shorthand only where this meaning is already clear.
- **Control service**: the authenticated operator-facing backend for monitoring and control. A future general implementation is named `rosen-control-service`.
- **UI**: the frontend used by a person. A future frontend is named `rosen-ui`; it may call a control service or a swap service, depending on the flow.

The existing `rosen-operator` is an oracle-operator daemon. Its MCP interface is the operator monitoring/control API, not the general Control service.

## Modules

- `contracts`: ErgoScript sources, compiler bridges, sigma helpers, and contract tests.
- `oracle-monero`: Monero address, hash, proof-message, and event encoding primitives.
- `monero-verifier`: Monero RPC, payment-proof verification, watch state, and persistence.
- `rosen-offchain`: canonical terms, protocol messages, transaction factories, indexers, deployment factories, chain synchronization, runtime contracts, AVL replay, Nostr, and end-to-end harnesses.
- `rosen-evidence`: connector API, shared evidence state, event encoding, read-only evidence collection, and conformance utilities.
- `rosen-connector-{monero,bitcoin,ergo,tron,ethereum,firo,parano1d}`: chain-specific receipt/evidence adapters and tests.
- `rosen-operator`: production operator daemon, live deployment drivers, monitoring, and MCP.
- `rosen-service`: production swap service for bots and agents, with authenticated HTTPS/MCP APIs, durable deal/nonce/outbox state, Nostr quorum collection, evidence rechecks, and direct/dispute settlement.
- `rosen-trace`: trace collection, persistence, authenticated deal/deployment search, redacted flow APIs, export, and visualization.
- `rosen-monitor`: read-only multi-deployment protocol history, active/past deals, service/asset statistics, disputes, issue detection, runtime collectors, Prometheus monitoring, and combined chain/trace dashboards. Configuration and APIs are documented in `specs/rosen-monitor.md`.

## Build and verification

Use the installed Java 17 toolchain:

```bash
export JAVA_HOME="$HOME/.local/opt/jdk-17.0.20.1+1"
export PATH="$JAVA_HOME/bin:$PATH"
```

Run the relevant checks before declaring work complete:

```bash
./gradlew test
python3 scripts/monero_vectors.py --check
git diff --check
```

For contract changes, at minimum run:

```bash
./gradlew :contracts:test :rosen-offchain:test :rosen-operator:test
```

Focused tests are useful during development, but a final change requires the full suite on the deliverable. Exercise real transaction construction and interpreter/prover verification for protocol changes, not just encoding or compilation checks.

## Coding conventions

- Match the surrounding Kotlin naming, formatting, data modeling, and serialization idioms.
- Confirm libraries in module build files before using them. Do not introduce dependencies without a demonstrated need.
- Add or strengthen tests for every behavior change. Include negative mutations and boundary conditions for contract changes.
- Keep comments and documentation synchronized with current behavior.
- Preserve canonical byte encodings and existing mainnet hashes unless a protocol change intentionally alters them. Update hash compatibility tests and call out intentional changes.
- Do not commit generated `build/` artifacts, deployment journals, local keys, passphrases, or node credentials. The `build/` and `deploy/` paths are for local artifacts and secrets.

## Contract invariants

- Authenticate protocol inputs with unique NFTs, script hashes, parent-core `SELF.id` checks, register relationships, and signatures. Positions alone are not authentication.
- Action boxes normally occupy `INPUTS(2)`. Every action contract must bind `SELF` at that position, require exactly one expected action NFT of amount 1, and require an output with the same proposition, full token collection, and at least the input ERG. Action recreation positions are fixed: AdmitOperator 2, SourceReport/NoDealMerge 1, OpenDispute 3, ServiceMerge 5, UserPayout 6, and DissolvePool 9. Deal/pool cores bind the low digit of context variable 0 to the same action output; DissolvePool uses selector 30 and its action contract alone enforces recreation at output 9. Parent-core NFT and recreation checks supplement these local checks.
- Role trackers must match their pool NFT and tracker script. Vault/deal relationships must match the vault NFT, collateral token, and deal-token id.
- Validate output proposition, value, tokens, registers, and state transitions. Output selector variables select positions only; they do not replace those checks.
- ServiceMerge requires four distinct fee-output indices. UserPayout requires five distinct fee-output indices, including when recipients or pool roles are shared.
- Vault, deal, pool, permit, and dispute cores intentionally share some recreated outputs with their action contracts. These shared checks are part of the design and must remain consistent.
- Fee/change inputs are not protocol-authenticated. Their requested output values and protocol state transitions provide the constraints instead.
- Vault action codes 1 and 5 are disabled and must continue rejecting arbitrary drains.
- AnnounceWithdrawal requires an unannounced vault, an otherwise identical recreation with new `R7 >= HEIGHT`, and the owner's `proveDlog(R4)`. CompleteWithdrawal requires only `HEIGHT > R7 + 5040` and the same owner proof; its outputs are owner-selected. Withdrawing with open deals permanently strands their boxes and reserved collateral because settlement requires the vault input.
- Pool formation is irreversible and uses eight operators with a five-signature quorum. Voting period is 180 blocks.
- Pool tracker actions are AdmitOperator (0), CreateDispute (1), CloseDispute (2), and DissolvePool (3); the retired TopUp action code (4) must remain rejected.
- CloseDispute spends the tracker at input 3 and a dispute bound to that pool at input 4. The dispute script checks its final result and deal relation. The tracker input's var 1 selects its successor. Preserve its script, full token vector with one returned dispute token, value plus dispute value, and R4-R9. Direct deal actions cannot add a tracker input without a dispute. Before deployment, follow `specs/pool-close-dispute-predeployment.md`.
- DissolvePool requires exactly 11 inputs: tracker, non-permit fee input, dissolve action, and all eight current permits in index order. Five sorted distinct operator signatures must cover `RPD1 || poolNftId || trackerBoxId`. It returns exact permit ERG/RSN stakes to registered owner P2PK outputs, returns tracker ERG to R7, and forbids pool/operator/dispute tokens in every output. Output 9 must recreate the dissolve action with the same script, the full token collection and at least the input ERG, and no other output may hold the dissolve NFT, so the shared action can dissolve further pools.
- Default source dispute windows (`120..360`), no-deal timeout (`360`), service timeout (`180`), report age (`30`), voting period (`180`), and dispute burn delay (`788400`) are mirrored by `RosenContractTiming`. `manifest.timing` may intentionally select different values and changes the corresponding script hashes; transaction factories, indexers, and planners must use the selected manifest values. `FIVE_BLOCK_CANARY` changes only withdrawal grace for legacy deployments, while `FIVE_BLOCK_PROTOCOL_CANARY` sets every protocol delay to five blocks.
- Do not weaken disabled actions, quorum checks, timeout checks, duplicate-output prevention, or NFT validation to make a test pass.

## Off-chain and connector rules

- Canonical terms and recipient commitments bind exact chain, asset, address/script, amount, vault, nonce, and pool roles.
- Evidence connectors independently validate transaction/receipt status, token contract, recipient, chain-specific amount policy, locator, inclusion, confirmations, and reorgs before signing. Monero accepts exact payment or overpayment of the committed amount and rejects underpayment. Firo accepts exact transparent outputs by `txid:vout`, rejects Spark-only addresses, and treats ChainLocks as final. Parano1d independently verifies ordinary native-NOID receipts, requires exactly one exact-recipient output and at least 18 blocks including the payment, and uses fresh service deposit addresses per accepted source deal.
- Monero payment checks use real proof verification and the 142-byte event encoding. Negative tests should mutate real valid proofs where available.
- Transaction factories, deployment factories, indexers, and contracts must use the same timing and deployment manifest.
- Preserve idempotent watch, nonce, txid, and signature behavior. Recovery must not create a second payment, settlement, or dissolution transaction.
- Dissolution signatures are explicit manual approvals bound to the current tracker. Persist terminal dissolved-pool markers in indexer snapshots, disable further automation after dissolution, and restore the active pool if the dissolution block reorgs.

### Protocol monitoring

- `rosen-monitor` treats confirmed Ergo history and each deployment manifest as authoritative. Runtime and trace samples are supplementary observations and must not overwrite canonical state.
- Keep terminal history, statistics, and issues consistent across restart and reorg replay. Write block journals, snapshots, and derived projections atomically.
- Do not expose clear address openings, proofs, keys, tokens, private Nostr content, or full trace payloads. Keep deal, trace, transaction, address, and unbounded asset labels out of Prometheus metrics.
- Trace collection uses authenticated deal/deployment search and redacted flow APIs. Preserve idempotent observation refreshes and multiple traces per deal.

### Bot/agent swap service

- `rosen-service` serves one deployment and a configured set of vaults. Each eligible vault offers quotes, and acceptance selects one vault by `quoteId`. Foreign-chain payments are broadcast by user/market-maker bots; the service coordinates terms, quorums, evidence, and Ergo actions without invoking wallet transfer methods.
- Payment instructions are released only after confirmed Commit. Quotes do not sign terms or reserve nonces. `(vaultId, nonce) -> dealId` is permanently persisted before Nostr fan-out independently for each vault, and the selected vault's next nonce is allocated only after its Commit confirms.
- HTTPS and MCP write operations share the same application, idempotency, and action-planning paths. Use separate read/write credentials, stable request ids, redacted errors, and the canonical envelope encodings.
- The backup recipient ErgoTree must accompany its committed hash and be available when constructing user payout.
- Independently recheck evidence before using quorums and before dependent settlement. Read-only collection must not invoke operator signing. Terminal deals must not re-enter Commit.
- Persist exact signed transactions and active input locks. Reconcile before retrying, replay pool/vault AVL state after restart/reorg, and keep direct and dispute transitions on the canonical factories and real interpreter/prover checks.
- Service configuration, API/MCP schemas, deal certificates, and recovery rules for the swap service are documented in `specs/rosen-service.md`.

## Live deployment and mainnet work

Live drivers include `realDealDeploy`, `reverseNonpaymentDeploy`, and `ethereumUsdtNonpaymentDeploy` in `rosen-operator`.

- Treat mainnet miner fees and locked stake as real costs. Follow the user-approved amounts and deployment scope.
- Use staged journals and record signed transaction ids before broadcasting where the driver supports it.
- Never blindly rebroadcast after a timeout. First inspect the journal, transaction, mempool, and output state. Reconcile confirmed outputs instead of duplicating them.
- Serialize node-wallet submissions; concurrent coin selection has produced double-spending rejections. Independent read-only validation may run concurrently.
- Wait for each operator admission to confirm before building the next. Recovery starts from the confirmed tracker formation count rather than replaying historical admissions.
- Prefer small token-output lookups for genesis confirmation when full transaction responses are slow.
- Use increased node timeouts and retries for the documented mainnet node. Do not print wallet secrets, API keys, private keys, proofs, or passphrases in logs or responses.
- Preserve old deployment artifacts and mark abandoned/rejected attempts for audit. Do not delete evidence to hide a failed run.

## Tests and artifacts

Tests use `kotlin.test` and JUnit 5. Cover direct and dispute paths, shared pool roles, output mutation, missing or incorrect NFTs, timeout boundaries, recovery, and duplicate-output rejection.

Deployment artifacts and verification reports belong under `build/`, not in commits. Check `git status` after builds and tests and remove generated files that are not needed for the task.

When documented behavior changes, update the relevant module documentation and this file.

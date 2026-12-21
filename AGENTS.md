# AGENTS.md

## Project overview

Rosen Intents implements cross-chain swaps secured by Ergo collateral vaults and 5-of-8 federated oracle pools. The repository contains Kotlin/JVM off-chain software, ErgoScript contracts, blockchain evidence connectors, deployment drivers, and operator monitoring/control services.

The ErgoScript sources and real interpreter/prover tests are authoritative for protocol behavior. Keep Kotlin transaction builders and indexers consistent with those contracts.

## Modules

- `contracts`: ErgoScript sources, compiler bridges, sigma helpers, and contract tests.
- `oracle-monero`: Monero address, hash, proof-message, and event encoding primitives.
- `monero-verifier`: Monero RPC, payment-proof verification, watch state, and persistence.
- `rosen-offchain`: canonical terms, protocol messages, transaction factories, indexers, deployment factories, Nostr, and end-to-end harnesses.
- `rosen-evidence`: connector API, shared evidence state, event encoding, and conformance utilities.
- `rosen-connector-{monero,bitcoin,ergo,tron,ethereum}`: chain-specific receipt/evidence adapters and tests.
- `rosen-operator`: production operator daemon, live deployment drivers, monitoring, and MCP.
- `rosen-trace`: trace collection, persistence, export, and visualization.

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
- Action boxes normally occupy `INPUTS(2)` and must carry the expected action NFT and be recreated according to the parent contract.
- Role trackers must match their pool NFT and tracker script. Vault/deal relationships must match the vault NFT, collateral token, and deal-token id.
- Validate output proposition, value, tokens, registers, and state transitions. Output selector variables select positions only; they do not replace those checks.
- ServiceMerge requires four distinct fee-output indices. UserPayout requires five distinct fee-output indices, including when recipients or pool roles are shared.
- Vault, deal, pool, permit, and dispute cores intentionally share some recreated outputs with their action contracts. These shared checks are part of the design and must remain consistent.
- Fee/change inputs are not protocol-authenticated. Their requested output values and protocol state transitions provide the constraints instead.
- Vault action codes 1, 5, 6, and 7 are disabled and must continue rejecting arbitrary drains.
- Pool formation is irreversible and uses eight operators with a five-signature quorum. Voting period is 180 blocks.
- Pool tracker actions are AdmitOperator (0), CreateDispute (1), and ConsumeReport (2); the retired TopUp action code (4) must remain rejected.
- Source dispute windows (`120..360`), no-deal timeout (`360`), service timeout (`180`), report age (`30`), voting period (`180`), and dispute burn delay (`788400`) are hardcoded in the contracts. Off-chain timing constants must match them; `manifest.timing` only parameterizes withdrawal commit grace and rejects overrides of the fixed protocol values.
- Do not weaken disabled actions, quorum checks, timeout checks, duplicate-output prevention, or NFT validation to make a test pass.

## Off-chain and connector rules

- Canonical terms and recipient commitments bind exact chain, asset, address/script, amount, vault, nonce, and pool roles.
- Evidence connectors independently validate transaction/receipt status, token contract, recipient, amount, locator, inclusion, confirmations, and reorgs before signing.
- Monero payment checks use real proof verification and the 142-byte event encoding. Negative tests should mutate real valid proofs where available.
- Transaction factories, deployment factories, indexers, and contracts must use the same timing and deployment manifest.
- Preserve idempotent watch, nonce, txid, and signature behavior. Recovery must not create a second payment or settlement transaction.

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

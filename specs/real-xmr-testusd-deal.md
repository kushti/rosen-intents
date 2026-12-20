# Context

Prepare for one real success-path exchange of 0.6 testnet XMR for 120.00 testUSD on Ergo mainnet at 200 testUSD/XMR. The formed 5-of-8 pool will be reused. testUSD will use two decimals, making the destination amount and vault reservation 12,000 raw units.

This approval covers only Step 1: implementation and local/preparation checks. It does not authorize asset issuance, Ergo broadcasts, XMR transfers, or testUSD transfers.

# Approach

Build the resumable live-deal driver and missing configuration now. Keep the previous v5 deployment and reports intact. The later real-deal stages remain the agreed roadmap and will use a new journal under `build/rosen-real-xmr-testusd-v1`.

# Key changes for Step 1

- Add `RosenRealDealDeploy.kt` and a `realDealDeploy` Gradle task with `setup`, `commit`, `source`, `destination`, and `verify` stages. Each stage will persist terms, transaction ids, box ids, evidence digests, report heights, and payment output indices, and will guard against duplicate payments when resumed.
- Extend node wallet helpers for asset issuance and testUSD payment, and Monero helpers for subaddress creation, transfer, and proof generation. Keep private keys and Monero proofs out of logs.
- Add optional `ERGO_ASSET_ID` configuration and pass it to `ErgoEvidenceConnector` in `Main.kt`; default to native ERG. Test token and native-asset configuration.
- Use the real Monero and Ergo evidence pipelines for source and destination digests, with five genuine operator signatures for SourceReport and direct ServiceMerge.
- Cover direct-ServiceMerge context types for vault, deal, and action inputs, exact testUSD recipient/asset/amount evidence, negative mutations, configuration parsing, and stage/journal recovery.
- Run local preparation checks only: full unit/contract tests, Monero vectors, compilation, and diff checks. Read-only service/balance preflight may be performed; restarting stopped Monero services is allowed only if needed for RPC readiness and does not include transfers or mining for this deal.

# Recorded roadmap after preparation

1. Issue `testUSD` with 1,000,000 raw units and two decimals, a new vault NFT, and two deal tokens in separate Ergo mainnet transactions. Fund a new vault with 900,000 raw testUSD and 0.02 ERG, leaving 100,000 raw units for service payment.
2. Commit nonce-0 terms: 600,000,000,000 piconero, correct Monero SOURCE/SERVICE_DEPOSIT commitments, Ergo chain id 4, testUSD asset id, exact recipient proposition commitment, and `minimumReceiveAmount=payoutAmount=12000`.
3. Pay 0.6 testnet XMR after Commit, wait five confirmations, generate a fresh deal-bound proof, derive the real source digest, collect five stamps, and broadcast SourceReport.
4. Pay 12,000 testUSD raw units to the user, wait one Ergo confirmation, derive the real destination digest, collect five stamps, and broadcast direct ServiceMerge.
5. Verify the user payment, closed deal, zero outstanding, two returned deal tokens, 899,976 final vault collateral units, 0.016 final vault ERG, and four fee outputs containing 0.001 ERG and six testUSD units each.

# Verification for Step 1

- `./gradlew test`
- `python3 scripts/monero_vectors.py --check`
- `git diff --check`
- Exercise stage construction, evidence evaluation, and journal recovery with mocked RPC; do not execute the real-deal stages.

# Assumptions

- The existing pool and locally controlled eight operators are acceptable for the later canary.
- The old collateral and vault remain untouched.
- Five Monero confirmations and one Ergo confirmation will be used later.
- The later run is the direct success path only.
- The Monero daemon and wallet are currently stopped; the later run requires synchronized services and at least 0.6 XMR plus transfer fee in unlocked balance.
- TestUSD is valueless test collateral, while later Ergo mainnet miner fees are real.

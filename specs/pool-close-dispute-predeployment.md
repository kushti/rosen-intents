# Pool continuity checks before deployment

Use the contract family built from the intended source revision. A CloseDispute spend must consume a dispute bound to the pool and recreate the pool with the exact script, token vector, ERG value and registers required by `rosen_pool.es`. The direct settlement regression in `RosenReportSpec` must reject an unrelated spent pool. The four dispute settlement forms must remain accepted.

Run the contract and consumer suites with Java 17:

```bash
./gradlew :contracts:test :rosen-offchain:test :rosen-operator:test :rosen-service:test --continue
python3 scripts/monero_vectors.py --check
git diff --check
```

The contract change creates a new pool script hash and changes the vault and dependent action hashes. `RosenRuntimeContractsTest` pins a sample predeployment family; derive the actual descriptor from the chosen network, action NFTs, timing and fee parameters. Do not copy hashes from an earlier descriptor. Check that each pool NFT is issued with total supply one before creating a tracker.

Local interpreter/prover tests establish script behavior, not node admission. The `verify-node` command in `rosen-mainnet-canary.md` checks network and index capabilities only. Before deployment, the operator must construct a signed transaction from boxes visible to a synchronized target node, submit it to the node's `/transactions/check` endpoint without broadcasting, and retain the response and cost evidence. This acceptance check is pending. The current repository also has a `RosenTimingSpec` failure on unchanged `master`; resolve that mismatch before treating the full suite as a deployment receipt.

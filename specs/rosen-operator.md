# Rosen operator daemon

`rosen-operator` is the production runtime for one `(deploymentId, poolId, operatorIndex)` identity. A process can serve several roles for that pool, such as `attestation,source`. Run separate processes for other pools or operator indices. Contract bytes and prover/interpreter vectors remain authoritative.

## Runtime responsibilities

- Reconstruct tracked pools, permits, actions, vaults, deals, and disputes from confirmed Ergo blocks.
- Persist a canonical block cursor, transaction journal, indexer snapshots, pool AVL provers, Nostr outcomes, approvals, outbox actions, and audit records in PostgreSQL.
- Issue pre-deal/payment stamps over Nostr while automation is enabled.
- Verify Monero proofs and evidence currency, vote in disputes, and finalize disputes when their on-chain conditions hold.
- Sign and broadcast prepared actions through AppKit. Every broadcast has a durable state and can be retried only as the exact original signed transaction.
- Expose health, status, traces, Prometheus metrics, and an authenticated MCP monitoring/control API.

## Configuration

Configuration comes from the deployment descriptor and environment. Start with a synced Ergo node with block, transaction, token, and address indexes enabled, PostgreSQL, at least one Nostr relay, and— for source/destination roles—synchronized RPC endpoints for the selected evidence chains.

Required settings:

| Variable | Meaning |
|---|---|
| `ROSEN_DESCRIPTOR` | Deployment descriptor JSON |
| `CHAIN_START_HEIGHT` | First Ergo height belonging to the deployment |
| `CHAIN_SNAPSHOT_INTERVAL_BLOCKS` | Snapshot interval, default `100` |
| `ERGO_NODE_URL` / `ERGO_NODE_API_KEY` | Ergo node URL and optional API key |
| `POSTGRES_JDBC_URL` / `POSTGRES_USER` / `POSTGRES_PASSWORD` | Operator database |
| `ROSEN_POOL_ID` / `ROSEN_OPERATOR_INDEX` | Pool NFT and registered slot `0..7` |
| `ROSEN_ROLES` | Comma-separated `attestation`, `source`, `destination` |
| `ROSEN_OPERATOR_KEYSTORE_FILE` / `ROSEN_OPERATOR_KEYSTORE_PASS` | Encrypted protocol key and passphrase |
| `NOSTR_KEYSTORE_FILE` / `NOSTR_KEYSTORE_PASS` | Separate encrypted Nostr key and passphrase |
| `NOSTR_RELAYS` | Comma-separated `ws://` or `wss://` relay URLs |
| `MCP_READ_TOKEN` | Monitoring/MCP read credential, at least 32 characters |

Payment roles require the endpoints for every selected connector. Monero uses `MONERO_DAEMON_URL` and `MONERO_WALLET_RPC_URL`, with `MONERO_CONFIRMATIONS` defaulting to `10`.

### Evidence connectors

`EVIDENCE_CONNECTORS` selects the evidence adapters used by payment roles. The default is `monero`; supported values are `monero`, `bitcoin`, `ergo`, `tron`, `ethereum`, `firo`, and `parano1d`. One process can route different deals, and source/destination roles in one deal, to different connectors.

| Connector | RPC configuration | Default wire id | Evidence checked |
|---|---|---:|---|
| `monero` | `MONERO_DAEMON_URL`, `MONERO_WALLET_RPC_URL` | 1 | `check_tx_proof`, recipient commitment, at least the committed amount, inclusion hash, confirmations |
| `bitcoin` | `BITCOIN_RPC_URL` | 3 | Output `vout`, `scriptPubKey`, exact satoshis, block hash |
| `ergo` | Existing `ERGO_NODE_URL` | 4 | Output index, proposition, ERG/token amount, block id |
| `tron` | `TRON_RPC_URL` | 5 | Native TRX or TRC20 `Transfer`, receipt, log index, block hash |
| `ethereum` | `ETHEREUM_RPC_URL` | 6 | Native ETH or ERC-20 `Transfer`, receipt, log index, block hash |
| `firo` | `FIRO_RPC_URL`; optional `FIRO_RPC_USERNAME` / `FIRO_RPC_PASSWORD` | 7 | Exact transparent output `vout`, `scriptPubKey`, satoshis, block hash, ChainLock |
| `parano1d` | `PARANO1D_RPC_URL`; optional `PARANO1D_RPC_TOKEN` | 8 | Canonical native-NOID receipt, exact single recipient output, μNOID, header, 18-block finality |

Set `<CHAIN>_WIRE_CHAIN_ID`, `<CHAIN>_NETWORK`, and `<CHAIN>_CONFIRMATIONS` to override wire id, network, and finality policy. Existing Monero v1 `eventBytes`/`eventId` and wire ids remain compatible. Other connectors use the versioned `ergo-intent/chain-event/v1` envelope committing to chain/network, recipient commitment, asset, exact amount, transaction id, event index, and inclusion height. Firo accepts a canonical ChainLock immediately even below its numeric threshold. Parano1d counts blocks including the payment and enforces a minimum of 18 regardless of a lower request.

`TRON_TOKEN_CONTRACTS` and `ETHEREUM_TOKEN_CONTRACTS` accept comma-separated `assetId:contract` entries for token transfers. Native assets need no token contract entry. Tron and ERC-20 log parsing also validates the standard `Transfer(address,address,uint256)` topic.

Watch identity is `(chainId, dealId, reportKind)`. Replay identity is `(chainId, transactionId, eventIndex)`, where event index is Bitcoin/Firo `vout`, Ergo output index, Tron/EVM log index, or zero for Monero and Parano1d. This supports source and destination watches for one deal and multiple events in one transaction. A watch cannot switch to a different locator after its first evidence, and a second signature for the same watch is rejected.

Monero watches from the previous schema migrate with `chainId=monero` and `eventIndex=0`. MCP status and readiness expose per-connector health. Watch responses remain redacted and contain only chain, deal, role, status, inclusion height, and confirmation policy.

ARRR and Zano connectors require explicit shielded-evidence specifications. Transparent UTXO utilities may be reused where valid; public transaction data alone is not accepted as proof of a shielded payment. Firo is limited to transparent native FIRO as specified in `firo-integration.md`. Parano1d uses native-NOID receipts and fresh deposit addresses as specified in `parano1d-onboarding-plan.md`. Large Parano1d receipts are transported in bounded signed Nostr chunks and verified only after complete digest-checked reassembly.

Operational defaults:

- `OPERATOR_HTTP_HOST=127.0.0.1`, `OPERATOR_HTTP_PORT=9090`.
- `CHAIN_SYNC_POLL_MS=2000`, `EVIDENCE_POLL_MS=5000`.
- `MCP_CONTROL_ENABLED=false`; control requires a distinct `MCP_CONTROL_TOKEN` of at least 32 characters.
- `MCP_APPROVAL_EXPIRY_SECONDS=300`.
- `OPERATOR_READ_ONLY=false`. Read-only mode cannot enable MCP control.

Startup fails if the descriptor, network, script hashes, registered pool key, operator slot, role configuration, or keys are inconsistent. Keep the database private and back it up with the deployment descriptor. Passphrases and tokens belong in the service manager's protected environment, never in the descriptor, command line, logs, or MCP arguments.

### Deployment timing and test canaries

Default source opening/refund, service, voting, report-age, and dispute-burn delays are mirrored by `RosenContractTiming`. Explicit `manifest.timing` profiles can override them and intentionally change the corresponding script hashes; off-chain code must use the selected values. `FIVE_BLOCK_CANARY` changes only withdrawal grace for legacy deployments, while `FIVE_BLOCK_PROTOCOL_CANARY` sets every protocol delay to five blocks.

`RosenLiveDeploy`, `RosenVaultLiveDeploy`, and `RosenAdmissionDeploy` accept an optional `default`, `five-block`, or `five-block-protocol` profile argument. The legacy grace-only profile preserves protocol defaults except withdrawal grace. The full five-block profile intentionally changes all timing-dependent script hashes and must be used consistently in the descriptor, service, operators, and verification. The `ethereumUsdtNonpaymentDeploy` task runs the resumable `assets`, `requests`, `genesis`, `admissions`, `vault`, `preflight`, `commit`, `await`, `refund`, and `verify` stages for the Ethereum-USDT user-default canary. Wallet submissions are serialized because the node wallet rejects concurrent coin selection; genesis confirmation uses token-output lookups:

```bash
./gradlew :rosen-operator:ethereumUsdtNonpaymentDeploy \
  --args='<stage> <node-url> <api-key> <output-directory> <previous-pool-directory>'
```

The canary uses valueless testRSN and testUSD. It submits no Ethereum transaction and collects no source payment stamps. Its verification report records the rejected Commit+360 refund, successful Commit+361 NoDealMerge, and exact vault restoration.

Build and run:

```bash
export JAVA_HOME="$HOME/.local/opt/jdk-17.0.20.1+1"
./gradlew :rosen-operator:installDist
./rosen-operator/build/install/rosen-operator/bin/rosen-operator
```

## HTTP monitoring

- `GET /health/live`: process liveness.
- `GET /health/ready`: database, Ergo node, required relays, chain lag, and role-required Monero RPC checks. Paused automation is visible in status but does not make the process unhealthy.
- `GET /metrics`: Prometheus metrics without deal, transaction, or address labels.
- `GET /v1/operator/status`: authenticated sync, role, relay/RPC, watch, quorum, pause, and outbox status.
- `GET /v1/operator/actions?limit=50&offset=0`: authenticated outbox history.
- `GET /v1/operator/actions/{id}`: authenticated action details.
- `GET /v1/operator/traces/{traceId}`: authenticated redacted trace timeline.

Detailed endpoints require `Authorization: Bearer $MCP_READ_TOKEN`. Responses omit keys, passphrases, tokens, Monero addresses/proofs/txids, decrypted private messages, and raw database records.

Recommended alerts: readiness failure, chain sync lag, relay loss, Monero daemon/wallet failure, Ergo or Monero reorg, an action stuck in `PREPARED`, `SIGNED`, or `BROADCAST`, repeated worker errors, and automation paused unexpectedly.

## MCP

`POST /mcp` accepts bounded JSON-RPC 2.0 requests using MCP Streamable HTTP with JSON responses. Supported methods are `initialize`, the initialized notification, `ping`, `tools/list`, and `tools/call`. The adapter negotiates a supported protocol version and enforces request size, timeout, pagination, and tool-specific authorization.

Read tools:

- `get_operator_status`, `get_pool_state`, `get_deal_state`, `get_quorum_status`
- `list_watches`, `list_actions`, `get_action`, `get_trace`, `list_recent_errors`

Example request:

```json
{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_operator_status","arguments":{}}}
```

Control is separately opt-in. Available tools are `pause_automation`, `resume_automation`, `prepare_dispute_action`, `sign_pool_dissolution`, `prepare_pool_dissolution`, `execute_prepared_action`, `cancel_prepared_action`, and `retry_broadcast`. Within one operator process, approving, cancelling and marking an action signed are serialized: a cancelled action is never submitted, and a signed action can no longer be cancelled.

`pause_automation` immediately stops new automatic signatures and broadcasts while synchronization and monitoring continue. Resume uses `prepare=true` and a current `stateVersion`, followed by `execute_prepared_action` with `kind=resume`.

Dispute execution is two-step:

1. Prepare receives a tracked action, its `reportKind` (0 for the source payment, 1 for the destination payment), and current `stateVersion`. The result contains an id, exact request hash, policy result, and expiry.
2. Execute supplies `kind=outbox`, that id/hash, and the same state version. The daemon rechecks current inputs, policy, and AppKit validation before signing/broadcasting.

Example sequence:

```json
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"prepare_dispute_action","arguments":{"actionType":"VOTE","dealId":"<tracked-deal-id>","reportKind":0,"eventDigest":"<32-byte-hex>","stateVersion":123456}}}
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"execute_prepared_action","arguments":{"kind":"outbox","id":"returned-id","requestHash":"returned-hash","stateVersion":123456}}}
```

Pool dissolution uses the same prepared-outbox execution but requires five explicit operator approvals:

1. Each of five operators calls `sign_pool_dissolution` with its current `stateVersion`. The daemon checks the configured pool, registered slot/key, and current tracker, then returns a `DissolveStamp` over `"RPD1" || poolNftId || trackerBoxId`.
2. The coordinator supplies five stamps to `prepare_pool_dissolution` on one operator. The daemon validates deployment, pool, tracker, distinct sorted slots, and every signature, then creates a deterministic `DISSOLVE_POOL` outbox action with eight owner refunds, tracker residual, and one funding change/fee path. The dissolve action is spent without recreation.
3. Execute the returned id/hash with `execute_prepared_action` as above. AppKit receives every operator P2PK tree and declares the pool/operator/dispute token burns explicitly.

Dissolution is never triggered automatically by Nostr or dispute automation. Stale trackers, duplicate signers, wrong signatures, conflicting active inputs, and already dissolved pools are rejected.

Stale, expired, mutated, conflicting, or already executed approvals fail. Dispute actions accept only tracked objects and valid transitions. `retry_broadcast` submits only the exact already-signed transaction after checking its current status. No arbitrary transaction, arbitrary message signing, SQL, secret-reading, or unrestricted RPC tool exists. Every control call is audited with its scope, redacted arguments, hashes, and result.

For remote MCP access, keep the daemon on loopback and place an authenticated TLS proxy in front of it. Do not expose the control token to read-only agents.

## Recovery

The chain synchronizer stores every confirmed transaction and periodic indexer snapshots. Pool AVL provers are rebuilt from the confirmed journal. Startup restores the latest snapshot and replays subsequent transactions. If canonical block hashes diverge, the daemon finds the common ancestor, restores/replays to it, and resumes from the canonical block. Monero evidence is independently invalidated by inclusion-hash and confirmation checks.

A confirmed dissolution also persists a terminal dissolved-pool id. Restart accepts that terminal state, keeps `get_pool_state` and status queryable with `poolDissolved=true`, disables automation readiness and new signatures, and continues exact outbox reconciliation. Reorging the dissolution block restores the active pool and clears the marker.

Outbox states are `PREPARED`, `APPROVED`, `SIGNED`, `BROADCAST`, `CONFIRMED`, plus `FAILED`, `REORGED`, and `CANCELLED`. Recovery checks the original transaction before any retry and does not blindly replace or rebroadcast it. One process must own the database. At startup, any action left in `APPROVED` was stopped before it was stored as signed and submitted: it becomes `CANCELLED` and releases its boxes. An action left in `PREPARED` can still be approved until it expires, then it becomes `CANCELLED` too. Any action left in `SIGNED` at startup is checked against the synchronized chain and the mempool of the node before new actions are accepted: it becomes `CONFIRMED` if it is already in a block, `BROADCAST` if it is in the mempool, or `FAILED` (releasing its boxes) if it is in neither and the last full block of the node is synchronized. If the node cannot answer, or has a block that is not synchronized yet, the action stays `SIGNED`, keeps its boxes locked, and is checked again in every later round. Start with a synchronized node: while a node is still catching up with the network, a transaction that was mined in the meantime looks absent. A broadcast transaction that is neither in a block nor in the mempool of the node becomes `FAILED`, or `REORGED` after a reorganization, and releases its boxes. Automatic votes and finalizations are tried at most once per block. Database uniqueness and active input conflicts prevent duplicate actions across restarts and workers.

Before a funded deployment, run a node-backed read-only dry run from the correct deployment start height. Compare pool, permit, vault, deal, dispute, and AVL state with the reference indexer, exercise health/status/MCP read tools, and run the existing canary contract and AppKit flows without broadcasting.

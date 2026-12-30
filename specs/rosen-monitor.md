# Rosen protocol monitor

`rosen-monitor` is a read-only, multi-deployment monitoring service for confirmed protocol history, active deals, service/asset statistics, disputes, operational issues, and trace visualization. It uses the canonical `RosenIndexer` and deployment manifest for every deployment. It has no signing keys and never submits transactions.

Confirmed Ergo state is authoritative. Service, operator, and trace HTTP APIs provide supplementary runtime observations; their absence or disagreement does not rewrite confirmed history. Historical coverage starts at each configured `chainStartHeight`.

## Build and run

```bash
export JAVA_HOME="$HOME/.local/opt/jdk-17.0.20.1+1"
./gradlew :rosen-monitor:installDist
./rosen-monitor/build/install/rosen-monitor/bin/rosen-monitor
```

Required environment:

| Variable | Meaning |
|---|---|
| `MONITOR_CONFIG` | Multi-deployment JSON configuration |
| `ERGO_NODE_URL` / `ERGO_NODE_API_KEY` | Ergo node with block, transaction, and box indexes |
| `POSTGRES_JDBC_URL` / `POSTGRES_USER` / `POSTGRES_PASSWORD` | Private monitor database |
| `MONITOR_READ_TOKEN` | Detailed JSON API credential, at least 32 characters |

The listener defaults to `127.0.0.1:9100`. Set `MONITOR_HTTP_HOST` and `MONITOR_HTTP_PORT` to change it. Keep it on loopback behind an authenticated TLS proxy for remote dashboard access. Optional settings are `CHAIN_SNAPSHOT_INTERVAL_BLOCKS=100`, `CHAIN_SYNC_POLL_MS=2000`, `MONITOR_RUNTIME_POLL_MS=5000`, `MONITOR_RUNTIME_STALE_MS=30000`, and `MONITOR_MISSING_TRACE_GRACE_SECONDS=300`.

Example configuration:

```json
{
  "deployments": [
    {
      "descriptorFile": "/srv/rosen/deployment.json",
      "chainStartHeight": 1500000,
      "serviceAliases": {"<vault-owner-public-key>": "market-maker-a"},
      "services": [{"name": "mm-a", "url": "http://127.0.0.1:9080", "readTokenEnv": "MM_A_READ_TOKEN"}],
      "operators": [{"name": "operator-a0", "url": "http://127.0.0.1:9090", "readTokenEnv": "OPERATOR_A0_READ_TOKEN"}],
      "traces": [{"name": "trace-a", "url": "http://127.0.0.1:9091", "readTokenEnv": "TRACE_A_READ_TOKEN"}],
      "issues": {
        "minimumCollateral": 10000,
        "minimumDealTokens": 2,
        "minimumNanoErg": 2000000,
        "poolFormationWarningBlocks": 20,
        "votingWarningBlocks": 10,
        "finalizedDisputeWarningBlocks": 2
      }
    }
  ]
}
```

Tokens are read from the named environment variables and are not stored in the JSON file. Runtime and trace endpoints are optional. A swap service is grouped by vault owner public key, with per-vault state and optional display aliases. Every valid vault and deal belonging to a manifest is indexed, not only the descriptor's genesis vault.

## Canonical history and recovery

Each deployment has an independent chain synchronizer and a monitor-private indexer. A PostgreSQL transaction writes the raw block journal, indexer snapshot, deal/vault/pool/dispute projections, transition events, and chain issues atomically. Terminal deals remain queryable after their live boxes are consumed.

Commit projections contain deal/vault/pool ids, owner, nonce, chains, assets, amounts, signed time, and deadlines. Clear source, deposit, receiving, and backup-recipient openings are not projected or exposed. The raw chain journal is private operational data.

Restart restores snapshots and replays the journal without duplicating events. A reorg rolls back the cursor and rebuilds derived history from the surviving canonical journal. Active states, terminal outcomes, statistics, and chain issues therefore follow the canonical branch; trace observations remain separate off-chain evidence.

## HTTP and dashboard

Unauthenticated process endpoints:

- `GET /health/live`
- `GET /health/ready`
- `GET /metrics`

Readiness fails when the last chain synchronization of a deployment did not succeed, for example because the Ergo node is unreachable, or when the monitor is more than two blocks behind the node.

Detailed JSON endpoints require `Authorization: Bearer $MONITOR_READ_TOKEN`:

- `GET /v1/monitor/overview?deploymentId=...`
- `GET /v1/monitor/deals?deploymentId=...&state=...&serviceId=...&vaultId=...&sourceChain=...&sourceAsset=...&destinationChain=...&destinationAsset=...&disputed=...&fromHeight=...&toHeight=...&fromSignedAt=...&toSignedAt=...&limit=...&cursor=...`
- `GET /v1/monitor/deals/{dealId}?deploymentId=...`
- `GET /v1/monitor/services?deploymentId=...`
- `GET /v1/monitor/vaults?deploymentId=...`
- `GET /v1/monitor/assets?deploymentId=...`
- `GET /v1/monitor/disputes?deploymentId=...`
- `GET /v1/monitor/pools?deploymentId=...`
- `GET /v1/monitor/issues?deploymentId=...&active=true|false`
- `GET /v1/monitor/traces?deploymentId=...&dealId=...`
- `GET /v1/monitor/traces/{traceId}?deploymentId=...&source=...`

Deal states are `ACTIVE`, `USER_PAID`, `SETTLED`, `REFUNDED`, and `PAID_OUT`. Responses include redacted terms, state transitions, disputes, issues, runtime samples, and trace summaries where available. Lists are bounded and deal pages use numeric cursor tokens.

The dashboard at `/` provides deployment overviews, active/past deals and filters, service and asset statistics, disputes, and issues. The `/traces` tab lists cached traces across deployments with deal and source links. Deal pages combine canonical and off-chain timelines. Trace pages show actor flow graphs, phase timelines, message status, retries/errors, quorum-message progress, payload hashes, and latency. Dashboard URLs are `/?deployment={deploymentId}`, `/deals/{deploymentId}/{dealId}`, and `/traces/{deploymentId}/{traceId}`.

Amount statistics are committed source volume, minimum destination receive volume, and collateral reserved/released. Ergo confirmations do not reveal actual foreign-chain paid amounts, so the monitor does not label minimum receive totals as actual destination volume. Aggregate amounts use decimal strings.

## Trace read API

`rosen-trace` accepts `TRACE_READ_TOKEN` for monitor-facing reads, falling back to `TRACE_TOKEN` for existing deployments. Ingest remains authorized by `TRACE_TOKEN`.

- `GET /v1/traces?dealId=...&deploymentId=...&traceId=...&from=...&to=...&limit=...&cursor=...` returns bounded trace summaries and requires the read token.
- `GET /v1/traces/{id}?redacted=true` requires the read token and removes message payloads and redacts observation errors.
- Existing trace HTML, flow, and JSONL export routes remain available for current deployments.

The monitor discovers traces by confirmed deal id, caches redacted flows, and refreshes them idempotently. Multiple traces for a deal retain separate ids and source collectors. A trace whose id is not 32-byte hex is skipped. Missing, incomplete, retrying, and erroring flows are diagnostics rather than canonical protocol outcomes.

## Issues

Chain rules use the deployment's manifest timing and exact contract boundaries. Normal protocol actions are labeled as action-required states, not proof of fraud.

- Deal actions: source timeout, destination service deadline, expired unfinalized voting, and finalized disputes awaiting report/merge/refund/payout.
- Disputes: missing quorum near the deadline and conflicting vote digests.
- Vaults: withdrawal with open deals, stranded deals after withdrawal, closed Commit grace, and low collateral/deal tokens/nanoERG.
- Pools: stalled formation, missing permits, low dispute tokens, and dissolution with active references.
- Integrity: a transaction that spends a tracked box but is rejected by `RosenIndexer`.
- Runtime: unavailable/stale samples, readiness/relay/connector failures, chain-view disagreement, and actions stuck in `PREPARED`, `SIGNED`, or `BROADCAST`.
- Traces: missing flows after a grace period, incomplete terminal observations, retries, and errors.

Issues have stable keys, `INFO`/`WARNING`/`CRITICAL` severity, evidence, first/last observation, and a recommended action where applicable. They resolve when canonical state advances, a reorg removes their premise, or runtime health recovers.

## Metrics and alerts

Prometheus metrics include sync lag, reorgs, deals by state, open disputes, issues by rule/severity, rejected tracked spends, runtime health/staleness by configured source, incomplete traces, and trace errors. Deal, trace, transaction, address, and unbounded asset ids are not metric labels.

Recommended Alertmanager expressions:

```yaml
- alert: RosenMonitorSyncLag
  expr: rosen_monitor_sync_lag > 2
  for: 2m
- alert: RosenMonitorCriticalIssue
  expr: rosen_monitor_issues{severity="CRITICAL"} > 0
  for: 1m
- alert: RosenMonitorRuntimeUnavailable
  expr: rosen_monitor_runtime_healthy == 0
  for: 2m
- alert: RosenMonitorRejectedTrackedSpend
  expr: rosen_monitor_rejected_tracked_spends > 0
- alert: RosenMonitorTraceErrors
  expr: rosen_monitor_trace_errors > 0
  for: 5m
```

Also alert on process/readiness failure and sustained increases in `rosen_monitor_traces_incomplete`, stuck-action issues, and expired unfinalized voting.

## Verification

```bash
./gradlew :rosen-monitor:test :rosen-trace:test
```

Tests cover real transaction-factory direct/dispute/refund/payout flows, multiple vaults and asset pairs, exact timeout boundaries, PostgreSQL restart/reorg recovery, runtime collectors, authenticated trace discovery/redaction, API statistics, and HTML chain/trace visualization.

# Firo integration

**Status:** implemented for native transparent FIRO source and destination payment evidence.

**Scope:** Rosen Intents connectors in `rosen-connector-firo`, `rosen-service`, and `rosen-operator`. Spark and Lelantus addresses and assets are not part of this version.

## Payment evidence

The chain key is `firo`, the default wire chain id is `7`, and native FIRO uses the all-zero 32-byte asset id. Amounts are integer satoshis.

A payment is identified by `(txid, vout)`. The connector independently:

1. Calls `validateaddress` and requires a transparent valid response with a `scriptPubKey`. Spark-only responses are rejected.
2. Commits the script, amount, vault, nonce, and address field through `ChainRecipient`.
3. Loads verbose `getrawtransaction` and checks the returned txid, selected `vout`, exact script, and exact satoshi amount.
4. Requires canonical block inclusion and records the block height/hash.
5. Accepts either the configured numeric confirmation threshold or a canonical ChainLock. Currentness rechecks both the block hash and ChainLock/confirmation state before dependent settlement.
6. Emits the common `ergo-intent/chain-event/v1` digest. Replay identity is `(firo, txid, vout)`.

Underpayment and overpayment are rejected. Multiple outputs to one address remain distinguishable by `vout`. A Firo transaction index is required for arbitrary historical txid lookup. Address indexes and ElectrumX are optional discovery tools for payment bots; the connector does not need address scanning after receiving `(txid, vout)`.

## RCS-003 Bridge Expansion Kit review

The review follows [Rosen Contribution Standard RCS-003](https://github.com/rosen-bridge/rcs/blob/master/rcs-003/README.md). RCS-003 does not currently provide an abstract Bitcoin-fork implementation, so this integration uses Firo Core RPC and the repository's existing UTXO evidence pattern.

| RCS area | Rosen Intents implementation |
|---|---|
| Multi-signer addresses | Collateral and settlement authority remain in the Ergo vault and 5-of-8 Rosen pools. User and market-maker bots broadcast foreign payments directly, so no Firo guard-custody wallet is introduced. |
| Data writing | Canonical signed `RosenDealTerms` bind chain, asset, vault, nonce, amount, recipient script, and pool roles. This is the intents metadata envelope; the payment locator binds that envelope to the Firo output. |
| Sufficient endpoints | Each service/operator can configure its own `FIRO_RPC_URL`. Independent operator nodes are recommended for production. Optional HTTP Basic credentials use paired `FIRO_RPC_USERNAME` and `FIRO_RPC_PASSWORD`. |
| Scanner/network | `FiroCoreRpc` implements transaction, address, block, head-height, and ChainLock queries. Submitted locators avoid a separate historical address scanner. |
| Address codec | Firo Core performs network-aware transparent address validation and returns the canonical output script used in commitments. |
| Rosen/observation extraction | `FiroEvidenceConnector` extracts the exact transparent output and canonical inclusion from signed-terms and locator inputs. |
| Event distinguishability | `(txid, vout)` distinguishes identical outputs and is persisted for replay prevention. |
| Finality and reorgs | Numeric confirmations and ChainLocks are supported. Block identity is retained and checked before signing and settlement. |
| Health check | Connector health calls `getblockchaininfo`; startup fails when an enabled connector lacks its RPC endpoint or paired credentials. |
| Transaction fees | User and market-maker bots select and pay Firo transaction fees. The evidence service does not invoke Firo wallet transfer methods. |
| Token support | This version supports native transparent FIRO only. |

A full deployment in the separate Rosen Bridge TypeScript watcher, guard, UI, and token-contract repositories additionally requires its own scanner/observation packages, guard wallet and transaction builder, health parameters, lock-transaction UI, wallet connector, and Ergo configuration tokens. Those packages are outside this intents connector and must not be inferred from this document.

## Live RPC verification

`FiroLiveRpcTest` is skipped during normal builds and can be enabled with `ROSEN_LIVE_FIRO=true` or `-Drosen.liveFiro=true`. It requires `FIRO_RPC_URL`, `FIRO_TXID`, `FIRO_ADDRESS`, and `FIRO_VOUT`; `FIRO_RPC_USERNAME` and `FIRO_RPC_PASSWORD` are optional paired credentials.

The test validates a real output through `FiroCoreRpc` and `FiroEvidenceConnector`, then checks a mismatched returned txid, an out-of-range output index, insufficient confirmations, canonical event digest generation, and currentness. It also passed against Firo Core v0.14.18.2 testnet using a confirmed 1 FIRO output included at height 1. JUnit recorded one executed test with no skips or failures. Public-peer synchronization did not provide headers in that run, so the node generated the test blocks itself.

## Operations and testing

Use a synchronized Firo Core node with transaction indexing enabled. Keep RPC on a private interface and credentials out of URLs and logs. Each operator should verify evidence through its own chain view.

Tests cover exact output and digest validation, wrong txid/vout/recipient/amount, missing transactions, Spark rejection, confirmation boundaries, immediate and later ChainLocks, noncanonical inclusion, reorgs, replay, RPC errors and health failures, read-only collection without signing, RPC decoding, decimal satoshi conversion, malformed responses, and authorization. Embedded-PostgreSQL tests verify signed-watch recovery, replay identity, and reorg transitions after restart. `ServiceCommitExecutorTest` runs direct and paid-dispute settlement with Firo terms and canonical event digests through real AppKit transaction construction and interpreter/prover checks. See `rosen-connector-firo/src/test` and `rosen-service/src/test`.

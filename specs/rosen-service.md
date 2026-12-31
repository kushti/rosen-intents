# Rosen swap service for bots and agents

`rosen-service` is the deployable swap service for one deployment and a configured set of vaults. It exposes equivalent authenticated HTTPS and MCP interfaces. Every eligible configured vault can offer a quote, and the user selects one vault by accepting its unique `quoteId`. User and market-maker bots keep foreign-chain wallet keys and broadcast payments themselves; the swap service signs canonical terms, coordinates Nostr quorums, independently validates evidence, and submits Ergo protocol transactions.

The service implements direct settlement, user non-payment refunds, service non-payment payout, and paid/unpaid source and destination disputes. Contract bytes, canonical terms, and real interpreter/prover behavior remain authoritative.

## Start and configuration

Build and run with Java 17:

```bash
./gradlew :rosen-service:installDist
./rosen-service/build/install/rosen-service/bin/rosen-service
```

Required core settings:

| Variable | Meaning |
|---|---|
| `ROSEN_DESCRIPTOR` | Existing deployment descriptor |
| `ROSEN_VAULT_IDS` | Comma-separated tracked vault NFTs offering quotes; the genesis vault in the descriptor must be included |
| `ROSEN_VAULT_ID` | Single-vault fallback used when `ROSEN_VAULT_IDS` is unset |
| `ROSEN_SOURCE_POOL_ID` / `ROSEN_DESTINATION_POOL_ID` | Formed payment pool NFTs |
| `CHAIN_START_HEIGHT` | First Ergo height belonging to the deployment |
| `ERGO_NODE_URL` / `ERGO_NODE_API_KEY` | Ergo node and optional API key |
| `POSTGRES_JDBC_URL` / `POSTGRES_USER` / `POSTGRES_PASSWORD` | Private service database |
| `ROSEN_OWNER_KEYSTORE_FILE` / `ROSEN_OWNER_KEYSTORE_PASS` | Vault owner protocol key and Ergo funding key |
| `NOSTR_KEYSTORE_FILE` / `NOSTR_KEYSTORE_PASS` | Separate Nostr key |
| `NOSTR_RELAYS` | Comma-separated relay URLs |
| `SERVICE_READ_TOKEN` / `SERVICE_WRITE_TOKEN` | Distinct credentials, each at least 32 characters |
| `SERVICE_QUOTE_PAIRS` | Semicolon-separated quote policies described below |

The owner key must match R4 of every configured vault. Additional vaults must descend from the same deployment and be present in the synchronized indexer. Source, destination, and attestation pools must be formed. Keep the database, descriptor, and keystores private. The listener defaults to `127.0.0.1:9080`; use `SERVICE_HTTP_HOST` and `SERVICE_HTTP_PORT` to change it. For remote access, keep the service on loopback behind an authenticated TLS proxy. Never put tokens or passphrases in URLs, MCP arguments, or logs.

Optional runtime settings are `CHAIN_SNAPSHOT_INTERVAL_BLOCKS=100`, `CHAIN_SYNC_POLL_MS=2000`, and `SERVICE_WORK_POLL_MS=5000`.

### Quote policies

Each `SERVICE_QUOTE_PAIRS` entry has nine colon-separated fields:

```
sourceChain:sourceAsset:destinationChain:destinationAsset:receiveNumerator:receiveDenominator:payoutAmount:minSourceAmount:maxSourceAmount
```

Amounts use the chains' canonical integer units. `minimumReceiveAmount = sourceAmount * receiveNumerator / receiveDenominator`, rounded down. The service checks pair support, source limits, tracked pools, current collateral, vault state, and withdrawal Commit grace before returning a quote. Quotes expire after five minutes and do not sign terms or reserve a nonce.

`SERVICE_DEPOSIT_ADDRESSES` accepts comma-separated `chainId:address` entries. Monero uses a fresh wallet subaddress when `MONERO_WALLET_RPC_URL` is configured, falling back to a configured address. Parano1d requires `PARANO1D_WALLET_RPC_URL` for source quotes and calls `paranoid_walletNextAddress` once for each newly accepted deal; a configured static Parano1d deposit is not used. Firo and other chains require their configured deposit address.

Evidence settings mirror the operator daemon: `EVIDENCE_CONNECTORS`, `<CHAIN>_WIRE_CHAIN_ID`, `<CHAIN>_NETWORK`, `<CHAIN>_CONFIRMATIONS`, `MONERO_DAEMON_URL`, `MONERO_WALLET_RPC_URL`, `BITCOIN_RPC_URL`, `TRON_RPC_URL`, `ETHEREUM_RPC_URL`, `FIRO_RPC_URL`, `PARANO1D_RPC_URL`, `TRON_TOKEN_CONTRACTS`, `ETHEREUM_TOKEN_CONTRACTS`, and `ERGO_ASSET_ID`. Firo also accepts paired `FIRO_RPC_USERNAME` / `FIRO_RPC_PASSWORD`; Parano1d accepts `PARANO1D_RPC_TOKEN` and separate `PARANO1D_WALLET_RPC_URL` / `PARANO1D_WALLET_RPC_TOKEN` settings for fresh source-deposit addresses. Every chain used by a quote pair must have its connector and read-only RPC configured. Default wire ids are Monero 1, Bitcoin 3, Ergo 4, Tron 5, Ethereum 6, Firo 7, and Parano1d 8. Parano1d requires at least 18 blocks including the payment; higher configured thresholds are preserved.

## Payment-bot sequence

1. Call `GET /v1/service/catalog`, inspect each vault's collateral and operating state, and select a supported pair.
2. Submit `QuoteRequest` to `POST /v1/service/quotes`. The response contains one option per eligible configured vault, each with a unique `quoteId`, vault id, collateral asset, limits, and expiry.
3. Accept the option for the chosen vault with `DealProposal` to `POST /v1/service/deals/sign`. The response contains canonical `encodedTerms`, `dealId`, and the service's `RIS1` signature for that vault. Commit attestation proceeds asynchronously.
4. Poll `GET /v1/service/deals/{dealId}` until Commit confirms. Then retrieve `GET /v1/service/deals/{dealId}/certificate` for the portable certificate and payment instructions. Do not pay before confirmed Commit.
5. Broadcast the source payment from the user bot. Submit its locator and proof to `POST /v1/service/proofs` with `reportKind=0`. Firo uses the transparent transaction id and output `vout` with no proof string. Parano1d uses the logical transaction id, event index zero, and exported receipt hex.
6. Poll status until the deal is `USER_PAID`. Broadcast the destination payment from the market-maker bot and submit its evidence with `reportKind=1`.
7. Poll until `SETTLED`. If a payment is absent, request valid dispute/finalization/refund/payout actions through the action endpoint and poll their outbox states.

`backupRecipientTree` is required alongside `backupRecipientHash`. It is the exact ErgoTree whose Blake2b256 hash is committed in terms; user payout cannot be constructed from the hash alone. The certificate carries it for independent relayers.

## HTTPS API

Read endpoints require `Authorization: Bearer $SERVICE_READ_TOKEN`. Protocol writes require `Authorization: Bearer $SERVICE_WRITE_TOKEN`.

- `GET /health/live`: process liveness.
- `GET /health/ready`: database, chain sync, relays, and required operator catalogs.
- `GET /metrics`: Prometheus metrics without address, proof, or deal labels.
- `GET /v1/service/catalog`: deployment, per-vault certificates, owner/attestation identities, collateral/capacity, operating state, and supported chains/assets.
- `GET /v1/service/status`: chain, relay, catalog, deal, and outbox counts.
- `GET /v1/service/deals/{dealId}`: confirmed state, quorum progress, pending actions, transaction ids, deadlines, dispute summary, and valid next actions.
- `GET /v1/service/deals/{dealId}/certificate`: selected vault id, canonical terms, service signature, pre-deal stamps, Commit id, per-deal key certificate, payment instructions, and backup tree. Available only after confirmed Commit.
- `GET /v1/service/actions/{id}`: exact Ergo outbox action state.

Protocol POST bodies use the canonical `ProtocolEnvelope` from `rosen-offchain`. Responses are signed with the vault-owner protocol key and can be checked with `ProtocolEnvelope.verifySignature`. The deployment id, trace id, request id, body hash, timestamps, and expiry follow `specs/rosen-offchain.md`.

| Endpoint | Request `messageType` | Body and result |
|---|---|---|
| `POST /v1/service/quotes` | `QuoteRequest` | Pair, amount, source/receiving address openings, backup hash/tree; returns `Quote` options across eligible vaults |
| `POST /v1/service/deals/sign` | `DealProposal` | `{quoteId}`; returns `ServiceTermsSignature` and asynchronous Commit state |
| `POST /v1/service/proofs` | `PaymentStampRequest` | `{dealId,reportKind,address,transactionId,eventIndex,proof}`; returns evidence/quorum status |
| `POST /v1/service/status` | `StatusRequest` | `{dealId}`; returns `StatusResponse` |
| `POST /v1/service/deals/{dealId}/actions` | `ServiceActionRequest` | `{dealId,action,reportKind?,paidDigest?}`; returns `ServiceActionResponse` |

The action path and body must name the same deal. Supported action names are `COMMIT`, `SOURCE_REPORT`, `OPEN_DISPUTE`, `FINALIZE_DISPUTE`, `SOURCE_DISPUTE_REPORT`, `SERVICE_MERGE`, `NO_DEAL_MERGE`, and `USER_PAYOUT`. `OPEN_DISPUTE` requires `reportKind` 0 or 1. `FINALIZE_DISPUTE` accepts a paid digest only with five matching votes and current evidence; omitting it finalizes not-paid after the voting deadline when no digest has a quorum. Arbitrary transactions are not accepted.

Requests are durably idempotent by `(authenticated identity, sender, requestId)`. An identical retry returns the original signed response; reusing the id for another operation or body returns HTTP 409. Invalid envelopes return 400, oversized envelopes 413, and unauthorized calls 401. Responses never intentionally expose private proofs or address openings except the payment instructions in the authenticated deal certificate.

## MCP

`POST /mcp` supports MCP Streamable HTTP with bounded JSON-RPC 2.0 requests and JSON responses. Methods are `initialize`, the initialized notification, `ping`, `tools/list`, and `tools/call`.

Read tools:

- `get_service_catalog`
- `get_service_status`
- `get_deal_status`
- `get_deal_certificate`
- `get_service_action`

Write tools, requiring `SERVICE_WRITE_TOKEN`:

- `request_quote`
- `accept_quote`
- `submit_payment_proof`
- `request_deal_action`

Arguments match the HTTPS bodies. Optional `requestId`, `traceId`, and `sender` supply protocol idempotency and tracing; omitted ids are generated. Supplying a stable `requestId` is recommended for retries. Results are available in `structuredContent`.

Example:

```json
{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_deal_status","arguments":{"dealId":"<32-byte-hex>"}}}
```

## State and recovery invariants

- Each vault nonce is permanently bound to one deal before any Nostr fan-out. Identical acceptance retries recover the same terms and deposit address; conflicting terms are rejected. Each selected vault advances its nonce independently and allocates the next nonce only after that vault's Commit confirms.
- Operator catalogs must match deployment, pool, slot, current tracker key, Nostr certificate, expiry, and relay policy. Every stamp is verified again before quorum use.
- Source and destination evidence is independently collected without invoking an operator signer. Recipient, asset, amount, locator, inclusion hash, confirmations, replay, report height, and reorg state are rechecked before reports or settlement. Source evidence is checked again before destination settlement.
- Ergo actions share one deterministic outbox across API calls and workers. States are `PREPARED`, `APPROVED`, `SIGNED`, `BROADCAST`, `CONFIRMED`, `FAILED`, `REORGED`, and `CANCELLED`. Unique active-input locks prevent competing actions. When a rollback removes the transaction of a `CONFIRMED` action, the action returns to `BROADCAST` and is reconciled again, or becomes `REORGED` if another active action already uses one of its boxes. After the earlier reconciliation checks, a `FAILED` action can become `REORGED` if the cursor matches the sampled node tip and the journal contains no output matching a spent input whose script differs from the funding script and whose creation height is at least the first journal transaction height. The parent transaction can still return.
- Signed bytes and JSON are persisted before node submission. Retries submit only the exact original transaction. A timeout alone does not authorize replacement or rebroadcast; node, mempool, journal, and original-input state are reconciled first.
- Each work round refreshes evidence, reconciles every open action, and then runs the planning pass; a failure in one of these steps does not stop the next, and a failure on one deal or action does not stop the rest of the reconciliation or planning pass. When another transaction in the local journal has already spent one of an action's inputs, the action becomes `CANCELLED` with error `input_spent`. This check reads only the journal, so a node outage cannot trigger it. `REORGED` and `CANCELLED` actions release their boxes: the service may then build a new transaction from the current boxes and reuse a funding box that is still unspent.
- Chain snapshots and journals restore the indexer and pool/vault AVL provers. Reorgs invalidate pending evidence/actions and restore canonical state. Terminal deals do not re-enter Commit.
- Public traces, metrics, audits, and errors exclude keys, tokens, passphrases, proofs, private Nostr content, and clear payment addresses. Sensitive terms openings remain only in the private database and authenticated certificate.

## Verification

`rosen-service` tests cover authenticated HTTPS/MCP calls, persistent idempotency, nonce conflicts, PostgreSQL restart, Nostr certificate/stamp validation, and real interpreter/prover execution for Commit, direct source report and merge, paid/unpaid source disputes, paid/unpaid destination disputes, no-deal refund, and user payout. Run:

```bash
./gradlew :rosen-service:test :rosen-evidence:test :rosen-connector-monero:test :monero-verifier:test
```

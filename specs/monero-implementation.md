# Monero implementation

Status: current implementation guide for the Rosen Monero evidence path. Contract rules belong to `../seed/rosen-intents-eip-0006.md`; transport and protocol envelopes belong to `rosen-offchain.md`; cryptographic background belongs to `monero-view-keys-and-payment-proofs.md`.

## 1. Module map

- `oracle-monero` implements Monero base58, address decoding, Keccak-256, address-bound hashes, proof messages, the 142-byte payment event, CLI helpers, and frozen test vectors.
- `monero-verifier` implements daemon/wallet RPC, `RosenMoneroPipeline`, in-memory and PostgreSQL Rosen watch stores, event logging, and the shared `Keystore` used by the operator daemon.
- `rosen-connector-monero` adapts `RosenMoneroPipeline` to the generic evidence-connector interface and persistent evidence store.
- `rosen-offchain` defines `RosenXmrAddressV1` commitments, canonical Rosen deal terms, operator signatures, and direct Ergo actions.
- `rosen-operator` configures connectors, runs operator monitoring/control, and contains the staged `realDealDeploy` driver and live proof checks.

The current path is federated: five of eight admitted operators independently verify evidence. Ergo contracts verify their signatures and deal state transitions, not the Monero proof itself.

## 2. Addresses and commitments

### 2.1 Decoding

`MoneroBase58` implements Monero's block-wise base58, which differs from Bitcoin's whole-string base58. Full 8-byte big-endian blocks become 11 characters; the final block uses the Monero-encoded-length table. The decoder rejects non-canonical padding.

`MoneroAddress.decodeAddress` returns `MoneroAddressInfo(network, kind, bytes)`:

- Standard and subaddress forms contain 69 bytes: one prefix byte, 32-byte public view key, 32-byte public spend key, and a four-byte checksum.
- Integrated addresses contain 77 bytes and are decoded for validation tests but rejected by address commitments and watch registration.
- The prefix identifies `MAINNET`, `STAGENET`, or `TESTNET` and the address kind.
- The final four bytes must equal the first four bytes of Keccak-256 over all preceding bytes. Keccak-256 is not SHA3-256.
- Multi-byte varint prefixes and non-canonical lengths are rejected.

The complete 69 bytes, including prefix and checksum, are used in commitments. No private view key is needed to call `check_tx_proof`; the verifier needs the full address, txid, deal-bound message, and proof.

### 2.2 Rosen address commitments

Canonical Rosen terms carry a 32-byte commitment instead of clear Monero addresses. `RosenMonero.addressCommitment` computes:

```text
blake2b256(
  "RosenXmrAddressV1" || fieldTag || vaultId || i64be(nonce) ||
  addressBytes69 || i64be(expectedAmount)
)
```

`fieldTag` is:

| Tag | Terms field | Meaning |
|---:|---|---|
| 0 | `sourceAddress` | User/source address expectation |
| 1 | `serviceDepositAddress` | Address to which the user pays the service |
| 2 | `receivingAddress` | Address to which the service pays the user |

For tags 0 and 1, `expectedAmount` is `sourceAmount`; for tag 2 it is `minimumReceiveAmount`. The vault id and nonce prevent reuse across deals. The amount binds the minimum expectation used later by payment checks. This commitment does not establish who the Monero sender was.

Only standard and subaddress forms are hashable. The vault id must be 32 bytes, the nonce non-negative, and the expected amount positive.

### 2.3 Deal and proof identity

`RosenDealTerms` is the canonical structure in `rosen-offchain/RosenDealTerms.kt`. Its fields include the vault/nonce, source and destination chains/assets, address commitments, exact amounts, pools, collateral payout, and dispute reserve.

```text
dealId = blake2b256("RID1" || encodedDealTerms)
```

Changing a deal term, including an address commitment or amount, changes the deal id and therefore the proof message and payment event. The deal must also be present in the tracker's current on-chain-derived state before a watch is accepted.

## 3. Proof message and payment event

### 3.1 Deal-bound proof message

`ProofMessage.proofMessage` returns:

```text
"ergo-intent/monero-payment/v1:" || lowercaseHex(dealId)
```

The result is 94 ASCII bytes: a 30-byte prefix plus 64 lowercase hex characters. It contains no newline, NUL, or uppercase hex. The exact string is passed to `get_tx_proof` and `check_tx_proof`; callers do not supply a substitute message to the Rosen pipeline.

### 3.2 Event encoding and digest

`Event.eventBytes` creates exactly 142 bytes:

| Offset | Size | Field |
|---:|---:|---|
| 0 | 27 | `ergo-intent/monero-event/v1` |
| 27 | 1 | Event format version, currently 1 |
| 28 | 1 | Event type, currently 1 for payment |
| 29 | 1 | Network code derived from the address: mainnet 0, stagenet 1, testnet 2 |
| 30 | 32 | Address hash |
| 62 | 32 | Invoice id, which is `dealId` |
| 94 | 32 | Monero txid decoded from daemon hex without byte reversal |
| 126 | 8 | Exact piconero amount, unsigned big-endian |
| 134 | 8 | Monero inclusion height, unsigned big-endian |

The address hash is:

```text
blake2b256("ergo-intent/monero-address/v1" || addressBytes69 || invoiceId)
```

The event digest is `blake2b256(eventBytes)`. Confirmation count is deliberately excluded: inclusion height and canonical block hash establish chain position, while current daemon height determines whether the payment meets the confirmation policy.

## 4. Current Rosen verification pipeline

### 4.1 Registration

`RosenMoneroPipeline.register` validates, in order:

1. The address decodes, matches the configured network, and is not integrated.
2. `reportKind` is 0 for source payment or 1 for destination payment.
3. The watch has not expired and the confirmation override is in `1..100`; otherwise the configured default is used.
4. Terms decode canonically and satisfy deployment dispute policy.
5. The relevant address commitment is recomputed. Kind 0 checks `serviceDepositAddress`; kind 1 checks `receivingAddress`.
6. The deal id is present in the current tracked deal set.

An accepted watch contains the deal id, encoded terms, full address opening, report kind, committed piconero amount, expiry, and confirmation requirement. Repeating an identical registration is idempotent; conflicting fields produce a conflict.

### 4.2 Attestation order

`RosenMoneroPipeline.attest` performs these checks:

1. Require an existing, unexpired watch. `REORGED` returns `reorged`; `REJECTED` returns its recorded reason.
2. Require a 64-character hexadecimal txid, otherwise `bad_txid`.
3. Reject a txid attached to another deal as `replay`.
4. Recompute the deal-bound message and call wallet `check_tx_proof`.
5. Require `good=true` and `inPool=false`, otherwise `bad_proof`.
6. Require the proof's received amount to be at least the watch amount, otherwise `wrong_amount`. Exact payment and overpayment are accepted; underpayment is rejected.
7. Fetch the transaction from the daemon. Missing transaction gives `tx_not_found`; a different returned hash gives `height_mismatch`.
8. Read inclusion height and canonical block header from the daemon. A mempool transaction remains `Pending(0, required)`.
9. Compute `confirmations = daemonHeight - inclusionHeight`. Below the watch requirement, store `CONFIRMING` and return `Pending(confirmations, required)`.
10. Build the 142-byte event and its digest using the committed watch amount, so an overpayment does not change the canonical deal amount or digest.
11. Ask the operator signer for a RIP1 payment stamp. On acceptance, store `SIGNED`, the digest, inclusion height/hash, locator, and proof.

The signed payload is:

```text
"RIP1" || paymentPoolId || dealId || reportKind || eventDigest || i64be(reportHeight)
```

`reportHeight` is an Ergo report height used by the direct action. It is distinct from the Monero inclusion height inside the event. Direct reports require fresh report height and five strictly ordered matching operator signatures.

### 4.3 Rejection and pending outcomes

| Outcome | Trigger |
|---|---|
| `unknown_deal` | No watch for the deal id |
| `expired` | Watch expiry reached |
| `reorged` | A prior reorg marked the watch |
| `bad_txid` | Malformed txid |
| `replay` | Txid already belongs to another deal |
| `bad_proof` | Wallet returns `good=false` or `inPool=true` |
| `wrong_amount` | Proof-received amount is below the deal amount |
| `tx_not_found` | Daemon does not know the transaction |
| `height_mismatch` | Daemon returns a different transaction hash |
| `Pending` | Mempool transaction or insufficient confirmations |

Rejection does not request an operator signature. Real RPC parse/validation failures are preserved as errors rather than being presented as successful verification.

### 4.4 Replay, freshness, and reorg handling

Watch state is `WATCHING`, `CONFIRMING`, `SIGNED`, `REJECTED`, `REORGED`, or `EXPIRED`. In-memory and PostgreSQL stores preserve registration identity and the txid-to-deal association. `MoneroWatchStoreAdapter` maps the same state into the generic evidence store.

`isCurrent` requires `SIGNED` state, the same report kind and digest, the canonical block hash at the original inclusion height, and sufficient confirmations. `checkReorgs` scans `CONFIRMING` and `SIGNED` watches and marks an entry `REORGED` if its block is above the current head or its hash no longer matches. Affected stamps stop being current, and dependent settlement must wait for fresh evidence.

## 5. RPC and real-deal flow

### 5.1 RPC methods

Daemon RPC provides:

- `get_transactions` for transaction hash, pool state, and inclusion height.
- `get_info` for current/target height and synchronization status.
- `get_block_header_by_height` for the canonical inclusion hash.

Wallet RPC provides:

- `check_tx_proof` for real payment-proof verification.
- `get_tx_proof` for generating a proof bound to the current deal id.
- `create_address` for fresh user/service subaddresses.
- `transfer` for the explicit live-test XMR payment.
- `get_height` for wallet liveness.

Private keys are used only in memory by the operator wallet/daemon and are not written to logs.

### 5.2 Source payment sequence

The staged `realDealDeploy` driver uses this order:

1. Deploy and confirm the pool, vault, and real deal Commit.
2. Create fresh user and service Monero subaddresses and put their commitments into the terms before Commit.
3. Transfer the exact XMR amount to the service deposit address after Commit confirms.
4. Wait for the required Monero confirmations; the current live-deal policy is five.
5. Generate a fresh proof bound to this deal id. Earlier proofs are never reused.
6. Let five operators independently register and attest the same payment with independent watch state.
7. Require one real event digest, collect five RIP1 signatures, and submit SourceReport at a fresh Ergo report height.
8. Continue with the destination evidence and direct ServiceMerge only after the source action confirms.

### 5.3 Restart and duplicate-payment protection

Each stage persists terms, transaction ids, box ids, report heights, evidence digests, and destination output index in `basis-state.json`. XMR and testUSD payment ids are recorded before confirmation waits. A stage first looks up its recorded transaction and resumes from it instead of issuing another payment. Monero proof material is stored separately in `source-proof.json`.

## 6. Persistence, privacy, and operations

`InMemoryRosenWatchStore` supports local tests and single-process runs. `PostgresRosenWatchStore` preserves Rosen watches across restarts. The generic evidence adapter supports the operator's shared evidence coordinator and health/status views.

Logs and public reconciliation reports use deal ids, digests, state, counts, and Ergo transaction ids. Clear Monero addresses, txids, and proof strings are confined to restricted local evidence. Public Nostr events do not carry them.

Relevant operator settings are:

- `EVIDENCE_CONNECTORS`, including `monero`.
- `MONERO_NETWORK`: `mainnet`, `stagenet`, or `testnet`.
- `MONERO_DAEMON_URL` and `MONERO_WALLET_RPC_URL`.
- `MONERO_CONFIRMATIONS`, defaulting to 10 when unset.
- `MONERO_WIRE_CHAIN_ID`, defaulting to 1.

The operator checks daemon and wallet health, watches reorgs and confirmation depth, and exposes redacted status through HTTP metrics and MCP monitoring. The shared `Keystore` protects operator and Nostr keys; passphrases are not logged.

## 7. Validation and current status

### 7.1 Verified live behavior

A real Monero testnet payment proof passed the actual daemon/wallet and Rosen pipeline. Nine live checks passed: initial valid wallet proof, accepted Rosen attestation, substituted proof character, truncated proof, wrong deal message, wrong real transaction, wrong recipient, wrong amount with zero signing requests, and a final valid-proof recheck.

The earlier Ergo mainnet basis deal used a synthetic event digest. The real proof was validated off-chain for a different test deal. The full real XMR/testUSD exchange has not yet been executed; `realDealDeploy` is the prepared staged driver for it.

### 7.2 Test commands

```bash
export JAVA_HOME="$HOME/.local/opt/jdk-17.0.20.1+1"
./gradlew test
python3 scripts/monero_vectors.py --check
```

Focused suites include `RosenMoneroPipelineSpec`, connector tests, proof-message/event tests, and real-deal journal recovery tests. Mocked negatives cover bad and in-pool proofs, underpayment, malformed txid, unknown transaction, expiry, replay, and reorg; an overpayment case confirms acceptance with the committed amount in the event digest. `realMoneroNegativeCheck` runs the real wallet mutations when local Monero testnet services are available.

### 7.3 Primary source references

- Address/base58: `oracle-monero/src/main/kotlin/p2pgate/monero/{MoneroBase58.kt,MoneroAddress.kt,Hashes.kt}`
- Message/event: `oracle-monero/src/main/kotlin/p2pgate/monero/{ProofMessage.kt,Event.kt}`
- Address commitments: `rosen-offchain/src/main/kotlin/p2pgate/rosen/offchain/RosenMonero.kt`
- RPC and verification: `monero-verifier/src/main/kotlin/p2pgate/monero/verifier/{MoneroRpc.kt,RosenMoneroPipeline.kt}`
- Persistence: `monero-verifier/src/main/kotlin/p2pgate/monero/verifier/{RosenWatchStore.kt,PostgresRosenWatchStore.kt}`
- Connector: `rosen-connector-monero/src/main/kotlin/p2pgate/rosen/connector/monero/MoneroEvidenceConnector.kt`
- Live flow: `rosen-operator/src/main/kotlin/p2pgate/rosen/operator/{RosenRealDealDeploy.kt,RosenRealMoneroNegativeCheck.kt}`

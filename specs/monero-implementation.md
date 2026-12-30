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

### 3.3 Payment set encoding and digest

A deal paid by 2 to 4 transactions uses a separate encoding. A single payment keeps the 142-byte event of section 3.2.

| Field | Bytes | Content |
|---|---:|---|
| domain | 31 | ASCII `ergo-intent/monero-event-set/v1` |
| count | 1 | Number of payments, 2 to 4 |
| network | 1 | As in section 3.2 |
| addressHash | 32 | As in section 3.2 |
| dealId | 32 | Deal id |
| amount | 8 | Committed deal amount, u64 big-endian; not the sum paid |
| per payment | 40 each | txid (32) then inclusion height u64 big-endian (8), sorted by txid as unsigned bytes |

`eventDigest = blake2b256(bytes)`. The length is `105 + 40n`, so it never equals 142, and the domain differs from the single event's. Contracts treat `eventDigest` as an opaque 32-byte value, so no contract changes with this encoding.

Test vector: network 2, addressHash 32 x `11`, dealId 32 x `22`, amount 500000000000, payments (`33` x 32, height 3000001) and (`aa` x 32, height 3000005): 185 bytes, digest `49835a8c09803bc8971bfb2f3a7f15cc3522e62532f1704ac913d39d00da9609`. `scripts/monero_vectors.py` encodes sets on its own and writes three more vectors (`eventSets`) into the frozen vector file.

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

A deal is paid by 1 to 4 Monero transactions. The requester sends the complete set in one request: `txid` and `proof` for one payment, or `payments`, a list of 2 to 4 `{txid, proof}`, never both. Every proof uses the deal-bound message of section 3.1. Operators do not add payments up across requests, because operators holding different subsets would sign different digests.

`RosenMoneroPipeline.attest` performs these checks in this order, so a request that fails several of them gets the first reason, and stores nothing until step 11. Requests for one deal are handled one at a time within a process.

1. Require an existing, unexpired watch. `REORGED` returns `reorged`; `REJECTED` returns its recorded reason. A request at or after the expiry is refused as `expired`. It marks the watch `EXPIRED` unless the watch is `SIGNED`: a signed watch keeps its state, because its stamp may be in a report that is still open to dispute, and the time in a request is the sender's. Expiry is judged on that time when the request is taken in; the daemon and wallet calls that follow are not timed again.
2. Require 1 to 4 payments (`bad_payment_count`), each with a 64-character hexadecimal txid (`bad_txid`). Txids are lowercased and sorted as unsigned bytes; a repeated txid is `duplicate_txid`.
3. On a watch that is already bound, require exactly the bound txids, otherwise `already_signed`. This comes before every check below, so a part of the bound set or a set with an extra payment is `already_signed`, not `Short` or `Pending`.
4. Reject a set with a txid attached to another deal as `replay`.
5. Recompute the deal-bound message and call wallet `check_tx_proof` for every payment. Require `good=true` and `inPool=false`, otherwise `bad_proof`; a proof that receives nothing is `no_payment`. Amounts are added with an overflow check (`amount_overflow`).
6. Fetch every transaction from the daemon, matched by hash. Two records for one transaction give `tx_details_unavailable`; a missing one gives `tx_not_found`. A transaction that is in the mempool or has no block height gives `Pending(0, required)`.
7. Require `unlock_time == 0` on every transaction (`locked_output`) and at least one readable output key per transaction (`tx_details_unavailable`). Then find, in every transaction, the outputs its proof pays to the watch address (section 4.2.1); a proof that pays none of them is `bad_proof`. The one-time keys of these outputs must be distinct across the set (`duplicate_output_key`). A tx proof shows that outputs exist, not that they can be spent: a locked output cannot be spent yet, and of two outputs to one address with the same key only one ever can. The other outputs of a transaction (change, other receivers) are not looked at.
8. For every payment read the block at its inclusion height with `get_block` and require the block to list the transaction. The block hash is taken from that same answer, so the recorded hash always belongs to a block that holds the payment. If the block does not list it (the chain changed after step 6), return `Pending(0, required)`. `confirmations` is the lowest `daemonHeight - inclusionHeight` of the set; below the watch requirement, return `Pending(confirmations, required)`, with `confirmations` reported as 0 when the daemon is behind the payment.
9. Require the sum to be at least the watch amount, otherwise `Short(received, required)`. Exact payment and overpayment are accepted. `Short` is not final: the watch stays open and a complete set can follow. It is reported as `wrong_amount` at the connector boundary.
10. Build the digest using the committed watch amount, so an overpayment does not change it: the 142-byte event for one payment, the set encoding of section 3.3 for two or more. On a watch that is already bound, every payment must still be at its recorded height and in its recorded block. If one is not, a reorg moved it: the watch becomes `REORGED` and the request is refused. The block hash is compared as well as the height because the digest covers heights only.
11. Bind the watch to the set in one atomic store step: payments, digest, inclusion records and paid output keys. On this first binding every txid is reserved for the watch, and the paid output keys are reserved for it only where the payer made the proof (`OutProofV2`). A txid or a paid output key reserved by another watch refuses the binding (`replay`, `output_key_reused`), whoever made the proof. From here on the watch can only sign this digest. A later request for the same set keeps the stored payments as they are, with the reservations made or not made at the first binding, also when the other party's proof is shown then.
12. Ask the operator signer for a RIP1 payment stamp; the signer reserves all txids of the set or none. On acceptance store `SIGNED` and only then return the stamp; if that write is refused, the stamp is withheld (`binding_lost`). If the signer answers with a refusal, a binding that is still `CONFIRMING` is released. If the signer fails without an answer, the binding stays; the same set is retried.

A bound watch accepts its own set again and signs it for a new report height. Nothing else is accepted for it.

The store decides the binding, not the request. `bind` judges the watch as it is stored at that moment: a watch without a digest takes the binding; a watch with the same digest keeps its stored payments and can only move from `CONFIRMING` to `SIGNED`; a `SIGNED` watch is never written again; any other digest is refused. `unbind` releases only a binding that is still `CONFIRMING` under the same digest. `REORGED` and `EXPIRED` are set through `transition`, which changes the status alone and applies only while the stored watch still holds the digest the decision was made on and is not already `REJECTED`, `REORGED` or `EXPIRED`. A `SIGNED` watch can become `REORGED` and never `EXPIRED`. So `bind` never rewrites or downgrades a stored binding. These rules hold per store call. Requests for one deal are serialized only inside one pipeline instance; several signing pipelines on one database are not a supported setup.

#### 4.2.1 Paid outputs and their reservation

`TxProofOutputs` reads the paid outputs out of the tx proof, as `wallet2::check_tx_proof` finds them. A proof holds one shared secret `S` and one signature for the transaction public key and for each additional one. Each signature is checked as `crypto_ops::check_tx_proof` version 2 checks it; a shared secret whose signature does not hold is not used, also when another record of the same proof is good. Output `n` pays address `(A, B)` when its key equals `Hs(8·S ‖ varint(n))·G + B` and its view tag, if it has one, agrees; the shared secret is the one of the transaction public key or of additional key `n`. This code is stricter than the wallet where the two could differ: only `OutProofV2` and `InProofV2` headers, canonical point and scalar encodings, and the `extra` fields public key (01), nonce (02) and additional public keys (04). A proof the wallet accepts and this code cannot read is refused. The two checks are separate: the wallet's answer gives the amount received, and this code gives the outputs, of which there must be at least one per transaction. Amounts are not matched to outputs one by one. A proof with several records can have an unusable record and still pay through another one. The wallet leaves the derivation of a failed additional record at zero and still tries it on the outputs, so its amount could count an output made for the all-zero derivation, which this code would not find. A transaction with such an output is refused whole (`bad_proof`).

A reservation names an output as `<spend key><view key>:<one-time key>`. Two deals meet on it only when the same address is paid with the same one-time key, which is the case in which only one of the two outputs can be spent. The same one-time key at another address is another output: a reservation includes the address's spend and view keys so that a match at another address does not block this one.

Only a payer proof reserves. Making an `OutProofV2` for an output at an address takes the secret key of the transaction that created it, so a reservation exists only where such a proof was shown. If two new watches first bind with payer proofs for the same address and one-time key, the second binding is refused while the first reservation is held. An `InProofV2` takes the private view key of the address: its holder can prove a copy of someone else's output in a transaction of their own. Such a proof is checked against existing reservations and makes none, so it cannot take an output away from the deal it really pays. This is a stated exception, not full uniqueness: a watch bound on a receiver proof does not stop a later watch from using the same address and one-time key, in that order. It rests on the receiver's own word that the payment arrived.

A reservation belongs to a watch, which is a deal and a report kind. The two report kinds of one deal are two watches: neither can use the other's payment or reserved output, and releasing one leaves the other's reservations.

`RosenMoneroPipeline.collect` runs the same checks and binding without a signer, and stores the binding as `SIGNED` directly. `SIGNED` therefore also marks evidence that was collected, not only evidence this process signed.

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
| `bad_payment_count` | No payment, or more than 4 |
| `bad_txid` | Malformed txid |
| `duplicate_txid` | The same txid twice in one set |
| `replay` | A txid already belongs to another deal |
| `bad_proof` | Wallet returns `good=false` or `inPool=true`, or the proof pays none of the transaction's outputs to the watch address |
| `no_payment` | A good proof that receives nothing |
| `amount_overflow` | The received amounts of the set do not fit in 64 bits |
| `tx_not_found` | Daemon does not know a transaction |
| `tx_details_unavailable` | The daemon's answer has a transaction twice or no readable output keys |
| `locked_output` | A transaction has a non-zero `unlock_time` |
| `duplicate_output_key` | Two paid outputs of the set share a one-time key |
| `output_key_reused` | A paid output is reserved by another watch |
| `already_signed` | The watch is bound to a different set, including a part of its own set |
| `multi_payment_unsupported` | The store or connector holds one payment per deal |
| `binding_lost` | The signer accepted but the store refused the `SIGNED` write; the stamp is withheld |
| `Short` (`wrong_amount` at the connector boundary) | The set adds up to less than the deal amount; not final |
| `Pending` | Mempool transaction, a transaction its block does not list, or insufficient confirmations on any payment |

Pre-signing validation refusals do not call the signer. A `binding_lost` result withholds a stamp already produced. Real RPC parse/validation failures are preserved as errors rather than being presented as successful verification.

### 4.4 Replay, freshness, and reorg handling

Watch state is `WATCHING`, `CONFIRMING`, `SIGNED`, `REJECTED`, `REORGED`, or `EXPIRED`. `CONFIRMING` now means bound to a set but not yet signed; a short or pending request, and a request refused before the binding step, holds no txid and writes nothing but an `EXPIRED` or `REORGED` mark where one applies. A watch left `CONFIRMING` by a stop between binding and signing answers for that set only; it is signed on the next request for the set, or released if the signer refuses that request. The pipeline no longer writes `REJECTED`. In-memory and PostgreSQL stores preserve registration identity and the association of every txid and reserved output of a bound set with its watch. `MoneroWatchStoreAdapter` maps the same state into the generic evidence store, which keeps the set in the `payments` column of `evidence_watches` and the reservations in `evidence_claims`, each held by a deal and a report kind. The legacy `rosen_watches` store holds one payment per deal and no output keys. Rows written before this change have no output keys, so their outputs are not compared with later deals. A database written by an earlier head of this change (bare output keys, no reservation mode) is not migrated; none is known outside test runs.

`isCurrent` requires `SIGNED` state, the same report kind and digest, and for every payment of the set the canonical block hash at its inclusion height and sufficient confirmations. `checkReorgs` scans `CONFIRMING` and `SIGNED` watches and marks an entry `REORGED` if the chain no longer reaches the block of any payment or its hash no longer matches. `get_info` reports the chain length, so the newest block is at `height - 1` and a payment at `inclusionHeight >= height` has lost its block. While the daemon reports a `target_height` above its height it is still catching up, and a short chain then decides nothing. A header the daemon cannot serve at that moment is not treated as a reorg and does not stop the check of the other payments; that payment is checked again on the next round. Block hashes are compared without regard to letter case. `REORGED` is final for the watch: no replacement set is signed, and a later request or a late `unbind` does not reopen it. Affected stamps stop being current.

## 5. RPC and real-deal flow

### 5.1 RPC methods

Daemon RPC provides:

- `get_transactions` with `decode_as_json` for transaction hash, pool state, inclusion height, `unlock_time`, `extra`, and one-time output keys with their view tags.
- `get_info` for current/target height and synchronization status.
- `get_block` by height for the inclusion block of a payment: its hash and its transaction list from one answer.
- `get_block_header_by_height` for the canonical hash at a recorded height, in `isCurrent` and `checkReorgs`.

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

Focused suites include `RosenMoneroPipelineSpec`, `TxProofOutputsSpec` (real testnet transactions and proofs, and synthetic cases for what they do not cover), connector tests, proof-message/event tests, and real-deal journal recovery tests. Mocked negatives cover bad and in-pool proofs, underpayment, malformed txid, unknown transaction, expiry, replay, and reorg; an overpayment case confirms acceptance with the committed amount in the event digest. `realMoneroNegativeCheck` runs the real wallet mutations when local Monero testnet services are available.

### 7.3 Primary source references

- Address/base58: `oracle-monero/src/main/kotlin/p2pgate/monero/{MoneroBase58.kt,MoneroAddress.kt,Hashes.kt}`
- Message/event: `oracle-monero/src/main/kotlin/p2pgate/monero/{ProofMessage.kt,Event.kt}`
- Address commitments: `rosen-offchain/src/main/kotlin/p2pgate/rosen/offchain/RosenMonero.kt`
- RPC and verification: `monero-verifier/src/main/kotlin/p2pgate/monero/verifier/{MoneroRpc.kt,RosenMoneroPipeline.kt}`
- Persistence: `monero-verifier/src/main/kotlin/p2pgate/monero/verifier/{RosenWatchStore.kt,PostgresRosenWatchStore.kt}`
- Connector: `rosen-connector-monero/src/main/kotlin/p2pgate/rosen/connector/monero/MoneroEvidenceConnector.kt`
- Live flow: `rosen-operator/src/main/kotlin/p2pgate/rosen/operator/{RosenRealDealDeploy.kt,RosenRealMoneroNegativeCheck.kt}`

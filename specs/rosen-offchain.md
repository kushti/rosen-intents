# Rosen off-chain protocol v1

Status: implementation draft for the contracts in `contracts/src/main/ergoscript`.
The contract bytes and prover/interpreter vectors are authoritative.
The production per-pool/per-operator runtime is `rosen-operator`; its configuration, recovery, monitoring, and MCP control plane are documented in `rosen-operator.md`.
The production swap-service bot/agent runtime is `rosen-service`; its HTTPS/MCP APIs, payment-bot flow, persistence, and recovery are documented in `rosen-service.md`.
Monero addresses, proof verification, event encoding, watch state, and live checks are documented in `monero-implementation.md`.

## 1. Actors and transports

**Vault** means the on-chain Ergo contract and its current box/state. **Swap service** means the market-maker service operating one or more vaults and coordinating deals. **Control service** means an authenticated operator-facing backend for monitoring and control. **UI** means the frontend used by a person; it may call a control service or a swap service, depending on the flow.

- User/UI, bots, and aggregator/service communicate over authenticated HTTPS or the equivalent scoped MCP service API.
- Aggregator/service and swap service communicate over authenticated HTTPS.
- Every interaction with an attestation, source, or destination pool operator uses Nostr.
- Pool operators do not expose HTTP, onion, or custom P2P APIs and do not need to communicate with one another.
- Ergo confirmed state is authoritative. Nostr relays and HTTPS services provide transport only.

The swap service or an independent relayer collects stamps. A user may publish end-to-end encrypted Nostr messages directly to relays without connecting to pool infrastructure.

## 2. Contract payloads

`encodedDealTerms` follows `seed/rosen-intents-eip-0006.md` §2.1. Integers are signed big-endian; variable address fields have an unsigned two-byte length and contain 1–256 bytes. Decoders reject non-canonical lengths, trailing bytes, negative values, zero amounts, and deployment-policy violations.

```
dealId = blake2b256("RID1" || encodedDealTerms)
serviceMessage = "RIS1" || encodedDealTerms
preDealMessage = "RIA1" || attestationPoolId || dealId
paymentMessage = "RIP1" || paymentPoolId || dealId || reportKind || eventDigest || i64(reportHeight)
```

Contract signatures use the 65-byte Rosen Schnorr core `(compressed R || unsigned z)` and challenge `blake2b256(R || message || compressed P) mod q`. A quorum is exactly five valid signatures with strictly increasing operator indices.

## 3. Message envelope

Every application message has this logical envelope. HTTPS JSON uses the same field names; private Nostr rumors carry it as encrypted JSON text.

| Field | Meaning |
|---|---|
| `version` | `1` |
| `deploymentId` | 32-byte deployment id, lowercase hex |
| `traceId` | 32-byte random id shared by the whole deal flow |
| `requestId` | 32-byte random id for one logical request |
| `parentMessageId` | optional preceding request/event id |
| `messageType` | value from §5 |
| `body` | message-specific JSON object |
| `bodyHash` | `blake2b256(canonicalBodyBytes)`, lowercase hex |
| `sender` | sender's certified identity id |
| `sentAt` | Unix seconds, decimal JSON string |
| `expiresAt` | Unix seconds, decimal JSON string |
| `signature` | optional Rosen signature over `"RIO1" || canonicalEnvelopeBytesWithoutSignature` |

Unsigned 64-bit JSON values are decimal strings. `canonicalBodyBytes` is UTF-8 JSON with lexicographically sorted object keys, no whitespace, and no trailing bytes. Contract payload fields contain lowercase hex of the canonical binary bytes; JSON is never used to derive a contract `dealId` or signature message.

Receivers reject unknown deployments/versions, malformed lengths, expired messages, replayed `(sender, requestId)` with a different body hash, and invalid signatures/certificates. Identical retries return the original outcome.

## 4. Identity certificates

Long-term Nostr keys are separate from Ergo protocol keys. A vault owner or pool operator certifies a 32-byte x-only Nostr public key with:

```
certificateMessage = "RIC1" || deploymentId || nostrPubkey || i64(expiresAt)
certificate = RosenSchnorr(protocolKey, certificateMessage)
```

A catalog binds this certificate to the on-chain vault/pool id and, for operators, tracker key index. A per-deal encryption key certificate replaces `nostrPubkey` with the one-time key and adds `dealId` after the deployment id using domain `RIDK1`. Recipients verify certificates before using a key.

## 5. Messages and event kinds

Private application rumor kinds:

| Kind | Message type |
|---:|---|
| 24100 | `QuoteRequest` |
| 24101 | `Quote` |
| 24102 | `DealProposal` |
| 24103 | `ServiceTermsSignature` |
| 24104 | `PreDealStampRequest` |
| 24105 | `WatchRequest` |
| 24106 | `WatchResponse` |
| 24107 | `PaymentStampRequest` |
| 24108 | `ProtocolError` |
| 24109 | `StatusResponse` |

Public event kinds:

| Kind | NIP-01 behavior | Content |
|---:|---|---|
| 7100 | regular | `PreDealStamp` |
| 7101 | regular | `PaymentStamp` |
| 7102 | regular | confirmed-deal hint |
| 7103 | regular | equivocation evidence |
| 7104 | regular | `DissolveStamp` |
| 37100 | addressable | aggregator/service catalog |
| 37101 | addressable | vault catalog |
| 37102 | addressable | pool catalog |
| 37103 | addressable | operator catalog |

NIP-44/NIP-59 wraps private rumors. Sensitive online messages use ephemeral kind `21059`; explicitly supported offline negotiation may use kind `1059`. NIP-17 kind `10050` advertises inbox relays, NIP-65 kind `10002` advertises general relays, and NIP-42 authenticates relay subscriptions when supported. NIP-40 expiry is not a confidentiality guarantee.

`PreDealStamp` body:

```
{poolId, vaultId, nonce, dealId, operatorIndex, signature, expiry}
```

`PaymentStamp` body:

```
{poolId, dealId, reportKind, eventDigest, reportHeight, operatorIndex, signature}
```

`DissolveStamp` body:

```
{deploymentId, poolId, trackerBoxId, operatorIndex, signature}
```

The signature covers `"RPD1" || poolNftId || trackerBoxId`. Dissolve stamps are
created only through an operator's explicit authenticated control approval;
receiving one never triggers automatic signing or broadcasting.

Public events never contain clear Monero addresses, txids, proofs, view keys, private terms openings, or decrypted trace payloads.

## 6. Flow

1. Aggregator queries swap services and returns execution options to the user.
2. User creates a per-deal encryption identity. Swap service and operators issue signed one-time keys for sensitive follow-ups.
3. Swap service returns canonical terms and its `RIS1` signature directly to the aggregator.
4. Swap service sends the same encrypted pre-deal request to all eight attestation operators. Each validates tracked state, service signature, next nonce, policy, and its durable nonce reservation.
5. Accepting operators publish public pre-deal stamps. Collector verifies and sorts five signatures and builds Commit.
6. Payment starts only after Commit confirms. Watch registrations and Monero openings/proofs are sent in per-deal encrypted gift wraps.
7. A swap service or relayer requests one `(eventDigest, reportKind, reportHeight)` payment payload. Operators independently verify and publish payment stamps. Collector sorts five matching stamps and submits the report within the contract report-age limit of 30 Ergo blocks.

Default protocol block delays are mirrored by `RosenContractTiming`. `manifest.timing` validates positive values and can intentionally select another profile, changing the affected script hashes. `FIVE_BLOCK_CANARY` changes only withdrawal grace for legacy deployments; `FIVE_BLOCK_PROTOCOL_CANARY` sets every delay to five blocks. Transaction construction, pool genesis, indexers, and service planners use the selected timing.

The owner may announce withdrawal once with action 6, preserving the vault script, tokens and all registers except `R7`. The vault may gain ERG on announcement, and Commit and both withdrawal actions may spend it at any input. Commit remains available through the configured grace height. Action 7 allows an owner-signed withdrawal strictly after `R7 + 5040`; the indexer then retires the vault and restores it if an earlier snapshot is restored. Deals normally settle well before this delay. Withdrawing with open deals is an abandonment exit: their boxes and reserved collateral become permanently unspendable because settlement requires the vault input.
8. If direct reporting fails, a relayer opens the existing dispute and operators vote using the same independently verified digest.

Each attestation operator durably enforces `(vaultId, nonce) -> dealId`; each payment operator enforces `txid -> dealId`. Same-object retries are idempotent and conflicts are rejected. Confirmed Commit finalizes nonce reservations; signed request expiry releases abandoned reservations.

## 7. Monero binding

For each terms field that denotes a Monero address, canonical terms carry a 32-byte commitment instead of clear text:

```
commitment = blake2b256(
  "RosenXmrAddressV1" || fieldTag || vaultId || i64(nonce) ||
  addressBytes69 || i64(expectedAmount)
)
```

`fieldTag` is 0 for `sourceAddress`, 1 for `serviceDepositAddress`, and 2 for `receivingAddress`. `expectedAmount` is `sourceAmount` for fields 0/1 and `minimumReceiveAmount` for field 2. The full decoded address opening is sent only to intended parties. This binding commits an address expectation and does not claim Monero sender identity.

For a Rosen Monero event:

```
invoiceId = dealId
proofMessage = "ergo-intent/monero-payment/v1:" || lowercaseHex(dealId)
eventDigest = eventId(Event(version=1, eventType=1, invoiceId=dealId, ...))
```

`Event` is the existing 142-byte encoding in `oracle-monero`. It binds address hash, invoice, txid, exact piconero amount, and Monero inclusion height. Confirmation count is excluded. Operators independently check the address commitment, proof, daemon inclusion, amount, confirmations, deadline, reorg state, and txid uniqueness before signing `RIP1`.

Before using a quorum, the collector rechecks that every selected stamp still has `SIGNED` watch state, the same canonical inclusion hash, and sufficient confirmations. Destination settlement also rechecks the source evidence. A reorg invalidates the affected quorum and blocks dependent settlement until fresh evidence is collected.

## 8. Evidence connectors

The operator routes foreign evidence through `EvidenceConnector` and `EvidenceCoordinator`. The connector registry resolves `sourceChain` for kind 0 and `destinationChain` for kind 1. Each operator independently validates its configured evidence before producing a stamp or vote; Ergo contracts continue to verify only the resulting 5-of-8 attestation.

Monero retains the proof and 142-byte encoding above. Bitcoin uses `txid+vout`, Ergo uses `txid+outputIndex`, and Tron/EVM use `txid+logIndex`. New-chain envelopes use `ergo-intent/chain-event/v1`, binding chain/network, recipient commitment, exact asset and amount, locator, and inclusion height. Connector-specific receipt, proof, asset, confirmation, and reorg rules are enforced before signing and again before voting.

Watch identity is `(chainId,dealId,reportKind)`, and replay identity is `(chainId,transactionId,eventIndex)`. Bitcoin and Firo use output `vout`, Ergo uses output index, Tron/EVM use log index, and Monero/Parano1d use zero. Watch state and connector health are persistent and available through redacted HTTP/MCP status. Parano1d receipt hex is transported in bounded, signed, digest-checked Nostr chunks when it exceeds the single-message budget; only complete receipts enter evidence verification. See `rosen-operator.md` for connector configuration and supported assets.

## 9. Trace mode

Every logical message has one trace record and linked send/receive/validation/processing observations. `traceId` correlates the initial quote, HTTPS calls, all Nostr fan-outs, Monero verification, stamp collection, and Ergo transactions. `requestId` identifies idempotent duplicates; `parentMessageId` identifies retries and causal history.

`trace=metadata` records every message with public payloads, hashes, sizes, and redacted private metadata. `trace=full` also records decrypted private envelopes and is accepted only in explicit local-development configuration with mock data. Trace data is never published to Nostr. JSON/JSONL export preserves deterministic ordering by `(traceId, recordedAt, observationId)`.

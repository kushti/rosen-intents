# Parano1d Onboarding Plan for Rosen Intents

**Status:** proposed implementation plan, 2026-12-13. No code has changed.
**Decision:** onboard Parano1d first, using portable payment receipts and direct Rosen pool attestations. Keep transparent Firo as the fallback, not a parallel workstream.
**Non-goals:** no bridge, custody, view-key escrow, new ErgoScript, Spark support, permanode dependency, or changes to the working Monero integration in the critical path.

## 1. Why Parano1d

Parano1d's ordinary payment receipt already authenticates the information Rosen needs:

- logical transaction id and inclusion height;
- output owners and amounts;
- Merkle inclusion proof;
- canonical-chain status through a live node;
- continued verification after the node's 42-block body-retention window.

The node exposes this through `paranoid_verifyReceipt`, returning `merkle_valid`, `canonical`, `confirmed`, and an `authenticated_summary` containing outputs with `amount_micronoid` and `owner`. This is a closer match to the existing Monero pipeline than Spark/Firo view keys, Zano watch-only accounts, or ARRR disclosure-index handling.

Sources:

- [Receipt model](https://github.com/ignotusnemo/parano1d/blob/main/docs/concepts/receipts.md).
- [JSON-RPC API](https://github.com/ignotusnemo/parano1d/blob/main/docs/reference/rpc.md).
- [Receipt implementation](https://github.com/ignotusnemo/parano1d/blob/main/noid_chain/src/consensus/receipt.rs).
- [Node installation and hardware requirements](https://docs.parano1d.org/operate/node).

The trust model remains the Rosen model: receipt verification is off-chain, while a 5-of-8 pool attests to the resulting event on Ergo. A valid receipt is not itself an Ergo consensus proof.

## 2. Integration shape

Add one isolated `:parano1d-verifier` Gradle module rather than refactoring the working Monero modules. Reuse their proven patterns for watch storage, API lifecycle, attestation posting, confirmation tracking, and tests. Extract chain-neutral code only when a second new adapter would otherwise duplicate it.

The module has four small parts:

1. **Encoding:** bech32m `o1…` address validation, μNOID amounts, transaction ids, receipt bundle validation, and canonical event encoding.
2. **RPC:** `verifyReceipt`, `getTx`, `getHeaderByHeight`, `getChainInfo`, `getBlockHash`, and `walletExportReceipt` for sender tooling.
3. **Pipeline:** deal registration, receipt verification, output/amount checks, finality gate, replay prevention, and reorg monitoring.
4. **Rosen signer:** canonical `eventDigest` generation and operator signatures compatible with the existing direct `RIP1` payment attestation.

Do not deploy a separate oracle box for this integration. Use the existing Rosen tracker and direct payment-attestation path. The oracle operators need Parano1d Core nodes, not active wallets or spending keys.

## 3. Deal and event binding

### 3.1 Required terms

Register Parano1d in the deployment manifest:

- a unique `sourceChain` code;
- a 32-byte native-NOID `sourceAsset` id;
- `sourceAmount` in μNOID;
- the chain's canonical bech32m address encoding.

Do not infer consensus identifiers from the display ticker alone; pin them in the manifest and test vectors.

### 3.2 Fresh deposit address is mandatory

`serviceDepositAddress` must be newly generated for every deal. The receipt has no invoice-message field comparable to Monero's proof message, so the fresh address is the primary way to prevent a payment from being reused for another deal.

Additionally, each transaction id may be registered to at most one deal. Reject reused transaction ids, repeated receipts, and any deal whose terms do not match the deposit address and amount.

### 3.3 Payment-output rule

Start with the simplest strict rule:

- `authenticated_summary.outputs` must contain exactly one output whose `owner` equals `serviceDepositAddress`;
- that output's `amount_micronoid` must equal `sourceAmount`;
- no second output to the same address is allowed.

This rejects partial payments, multi-transaction accumulation, and ambiguous repeated outputs. Multi-output batching can be designed later if users need it.

### 3.4 Canonical event

Use the generic Rosen event encoding proposed for payment reports:

```text
eventDigest = blake2b256(
    ASCII("RIE1")
    || reportKind                 // one byte: 0 source, 1 destination
    || i32(sourceChain)
    || dealId                     // 32 bytes
    || txid                       // 32 bytes
    || sourceAsset                // 32 bytes
    || bytes(payerAddress)        // i16 length + UTF-8 address
    || bytes(serviceDepositAddress)
    || i64(sourceAmount)          // μNOID
    || i64(inclusionHeight)
)
```

`payerAddress` is the receipt's input owner when exactly one distinct owner is authenticated. Version 1 rejects payments with zero or multiple distinct input owners, avoiding ambiguous encoding. A later version may define a canonical owner-list encoding.

Every operator independently recomputes the digest from the receipt and registered terms. Operators must not accept a precomputed digest from the caller. The direct Rosen signature remains over:

```text
ASCII("RIP1") || sourcePoolId || dealId || reportKind || eventDigest || i64(reportHeight)
```

`reportHeight` is the Ergo-height attestation field used by the Rosen contract; `inclusionHeight` is the Parano1d height committed in `eventDigest`. Do not confuse them.

## 4. Verification workflow

### 4.1 Registration

1. Validate the canonical Rosen terms and the fresh deposit address.
2. Reject integrated/unsupported address forms, wrong network, zero or overflowing amounts, and expired terms.
3. Store the terms, deposit address, expected amount, and replay state without logging sensitive receipt contents.
4. Confirm that the deal belongs to a tracked Rosen vault and tracked pools, consistent with the off-chain bootstrap rules.

### 4.2 Receipt submission and verification

The sender pays the deposit address, exports the confirmed receipt with `paranoid_walletExportReceipt` or `parano1d-cli receipt TXID`, and submits the receipt hex and transaction id.

Each operator independently:

1. Decodes at most 128 KiB of receipt data and rejects trailing or malformed input.
2. Calls `paranoid_verifyReceipt`.
3. Requires `merkle_valid = true` and `canonical = true`, and requires an authenticated summary.
4. Checks the returned transaction id against the submitted id and registered deal.
5. Applies the exact-one-recipient-output and exact-amount rules.
6. Reads the inclusion height from the authenticated summary, never from caller-supplied metadata.
7. Checks finality using `paranoid_getChainInfo`:

```text
chainInfo.height >= inclusionHeight + 17
```

Equivalently, require at least 18 blocks including the receipt's block. `confirmed` alone is not the finality policy; it is checked alongside the explicit height rule.
8. Checks the transaction and deal have not been used before, then signs the identical `eventDigest` and `reportHeight` used by the other operators.

The pool emits a direct source-report stamp only after five valid, identical operator signatures are available. If no quorum forms, no PAID attestation is produced; this is a liveness failure, not proof of non-payment.

### 4.3 Reorg handling

Before finality, poll `getChainInfo` and `getHeaderByHeight`:

- Cancel pending verification if the claimed header is no longer canonical or the claimed root/timestamp no longer matches.
- Keep replay state so a replacement payment cannot reuse the old transaction id.
- After attestation, retain the inclusion header identity and alert on any canonical change, even after the normal finality window.
- Do not require `parano1d-permanode`: the receipt remains independently verifiable after body pruning. A permanode may optionally support monitoring and operator diagnostics.

## 5. RPC and deployment requirements

Each Rosen operator runs its own Parano1d Core node and keeps JSON-RPC on loopback. Use independent nodes where practical; five signatures from processes sharing one node or one receipt-verification service do not provide independent chain-view assumptions.

Production hardware must meet the documented backend requirements: x86-64 with SSE4.1/PCLMULQDQ or ARM64 with NEON/PMULL. No mining is required.

For remote verification, use an authenticated private transport and the documented operator credential. `paranoid_verifyReceipt`, `getTx`, `getChainInfo`, and address validation are available within the documented operator scope, but wallet spending methods are not required. Never expose the unauthenticated RPC endpoint publicly.

Deployment configuration should include:

- Parano1d RPC endpoint and optional operator credential;
- chain/network and native asset ids;
- required finality of 18 blocks;
- maximum receipt size and request timeouts;
- Rosen pool/operator configuration;
- redacted structured logging;
- receipt/watch persistence suitable for restart recovery.

## 6. Implementation stages

### Stage 0 — pin the protocol and obtain real vectors

- Confirm exact `verifyReceipt` response fields and confirmation semantics on a pinned Core release.
- Obtain real receipts for one-page and multi-page spends, multiple outputs, wrong recipient, wrong amount, and non-canonical inclusion.
- Freeze chain/asset ids, event bytes, address handling, and the multiple-input-owner rule.
- Record independent encoder vectors before implementing the signer.

Exit: two independent implementations produce the same `eventDigest` for every vector.

### Stage 1 — adapter and single-operator verification

- Add `:parano1d-verifier` with encoding, RPC interfaces and HTTP implementations, strict output checks, replay store, and finality gate.
- Keep RPC interfaces fakeable in tests, following `MoneroDaemonRpc` and `MoneroWalletRpc`.
- Export a sender receipt and verify it using a real node, including a receipt older than the 42-block body window.

Exit: a valid payment is accepted, while wrong recipient, wrong amount, non-canonical receipt, premature receipt, and replay are rejected.

### Stage 2 — Rosen pool integration

- Generate canonical events and direct Rosen operator signatures.
- Run the full source-report flow through an existing tracked Rosen pool, then complete destination settlement against an Ergo vault.
- Test shared and distinct source/destination/attestation pools without changing contract templates.

Exit: a small capped Parano1d payment produces a valid 5-of-8 direct source stamp and an end-to-end Rosen settlement on Ergo.

### Stage 3 — deployment hardening

- Deploy independent operator nodes with persistent watch storage and monitoring.
- Exercise restart, RPC outage, receipt resubmission, reorg, and operator-unavailable cases.
- Document sender instructions and output/receipt export.
- Pin the Core release and smoke-test every RPC used after each upgrade.

Exit: operators recover without duplicate attestation, and no single RPC/watch-store failure silently produces a PAID quorum.

## 7. Test matrix

Unit and fake-RPC tests:

- valid receipt and exact output amount;
- malformed/oversized receipt and trailing bytes;
- wrong recipient, wrong amount, duplicate recipient output, wrong transaction id;
- missing authenticated summary, invalid Merkle proof, non-canonical receipt;
- below-18 and exactly-18 finality;
- replayed transaction id and replayed receipt;
- zero or multiple distinct input owners, which v1 rejects;
- expired deal and unknown deal;
- restart and idempotent resubmission;
- canonical-header replacement before and after attestation;
- redaction of addresses, receipt hex, and transaction ids from logs and API errors.

Integration tests:

- sender receipt export and independent verification by a second node;
- verification after the source body is pruned;
- identical event bytes from independent implementations;
- five identical signatures accepted and mismatched signatures rejected;
- full source-report and settlement flow on Ergo.

Use small capped amounts on mainnet unless a suitable public test environment is documented; do not assume a public Parano1d testnet exists.

## 8. Transparent-Firo fallback

If Parano1d receipt generation or operator deployment proves impractical, use transparent Firo instead:

- fresh transparent address per deal;
- `getaddresstxids` for candidate transactions;
- `getaddressdeltas` for recipient, amount, txid, and height;
- `getaddressutxos` for exact output validation;
- ordinary block/transaction RPCs for canonical confirmation and ChainLocks-aware finality.

This avoids all Spark work but requires every operator to maintain the Firo address index. Apply the same fresh-address, exact-output, replay, event-encoding, and 5-of-8 signing rules. ARRR and Zano remain deferred.

## 9. Explicit acceptance criteria

Parano1d onboarding is complete only when:

1. A real sender receipt is independently verified by at least five operator nodes.
2. All five produce the same canonical event and a valid Rosen direct source stamp.
3. Wrong recipient/amount, non-canonical evidence, premature evidence, and replay cannot produce a stamp.
4. The stamp resolves a real Rosen deal through settlement on Ergo without contract changes.
5. Verification still succeeds after the source node has pruned the payment body.
6. Restart, reorg, and RPC-failure behavior is documented and tested, with no sensitive receipt material in logs.

# Parano1d integration

**Status:** implemented for ordinary native-NOID payment receipts in Rosen Intents.

**Scope:** `rosen-connector-parano1d`, read-only service collection, operator signing, fresh deposit addresses, Nostr transport, and watch/recovery state. Parano1d tokens and contract-call receipts are separate evidence formats.

## Architecture

The chain key is `parano1d`, the default wire chain id is `8`, and native NOID uses the all-zero 32-byte asset id. Amounts are integer μNOID.

`Parano1dEvidenceConnector` uses the common watch store, `ChainRecipient`, `ChainEvent`, finality/currentness checks, and direct Rosen payment signer. It replaces the earlier proposal for a separate verifier pipeline and custom RIE1 event. The canonical event is the existing `ergo-intent/chain-event/v1` envelope with `(txid, eventIndex=0)` and the authenticated inclusion height.

Sources:

- [Parano1d receipt model](https://github.com/ignotusnemo/parano1d/blob/main/docs/concepts/receipts.md)
- [JSON-RPC API](https://github.com/ignotusnemo/parano1d/blob/main/docs/reference/rpc.md)
- [Receipt implementation](https://github.com/ignotusnemo/parano1d/blob/main/noid_chain/src/consensus/receipt.rs)
- [Node installation](https://docs.parano1d.org/operate/node)

## Addresses and terms

`paranoid_validateAddress` must return a valid canonical bech32m address and a 32-byte owner. `ChainRecipient` commits to those owner bytes, the exact amount, vault, nonce, chain, and address field.

Every newly accepted Parano1d source deal calls `paranoid_walletNextAddress` through `PARANO1D_WALLET_RPC_URL`. The service persists the returned fresh address with the deal and nonce before Nostr fan-out. Repeating acceptance of the same quote returns the persisted deal without allocating another address. Static configured Parano1d deposit addresses are not used.

The sender broadcasts the payment and exports its confirmed receipt with `paranoid_walletExportReceipt` or `parano1d-cli receipt TXID`. Operators need only core receipt/chain RPC methods; no operator wallet or spending key is required.

## Receipt verification

A proof submission contains the logical transaction id, event index zero, the deposit/recipient address, and receipt hex. Each service or operator independently:

1. Requires nonempty even-length hex with at most 128 KiB of decoded receipt data.
2. Calls `paranoid_verifyReceipt` and requires `merkle_valid=true`, `canonical=true`, and `confirmed=true`.
3. Requires an authenticated summary whose txid equals the submitted locator.
4. Validates the address again and requires exactly one authenticated output to that owner. Zero or duplicate recipient outputs are rejected.
5. Requires exact `amount_micronoid` equality with the committed amount. Underpayment and overpayment are rejected.
6. Reads `claimed_height` only from the authenticated summary and resolves the canonical header using `paranoid_getBlockHeader`.
7. Uses `paranoid_getChainInfo` to require at least 18 blocks including the payment. A higher configured threshold is honored.
8. Generates the common event digest and retains the header hash, height, proof, and replay identity.

A ChainLock analogue is not needed: Parano1d documents hard finality at 18 blocks and a maximum reorg depth of 17. Currentness still rechecks the stored header identity and finality threshold before dependent settlement, and canonical replacement moves the watch to `REORGED`.

Receipt verification establishes inclusion on the verifying node's canonical chain. Rosen's 5-of-8 direct source/destination stamp is the protocol attestation; the receipt alone is not an Ergo consensus proof.

## Nostr transport

Small proofs retain the existing `PaymentStampRequest` body. Larger receipt hex is split into bounded chunks with stable request ids, chunk index/count, and a Blake2b256 digest of the complete receipt text.

Every chunk is inside the vault-owner-signed canonical envelope and encrypted through the existing NIP-44/NIP-59 path. Operators bound chunk count, total size, assemblies, and expiry; accept duplicates and out-of-order delivery; reject conflicting chunks and digest mismatches; and attest only after complete reassembly. Resubmitting the same proof is idempotent and restores assemblies lost on restart. Receipt contents and chunks are not logged.

The tests exercise a full 128-KiB receipt through actual NIP-44/NIP-59 encryption and reassembly.

## Configuration and operations

Operator evidence uses:

- `PARANO1D_RPC_URL`;
- optional `PARANO1D_RPC_TOKEN` for bearer authentication;
- `PARANO1D_NETWORK`, `PARANO1D_WIRE_CHAIN_ID`, and `PARANO1D_CONFIRMATIONS` overrides.

The service additionally uses `PARANO1D_WALLET_RPC_URL` and optional `PARANO1D_WALLET_RPC_TOKEN` for fresh source-deposit addresses. Destination-only verification needs only the core endpoint.

Each operator should run an independent synchronized Parano1d Core node. Keep unauthenticated RPC on loopback. Remote access requires a private transport and scoped credential. Production hardware must provide the documented x86-64 or ARM64 proof-verification features. No mining or permanode is required; receipts remain verifiable after the 42-block body-retention window.

## Verification coverage

An opt-in `Parano1dLiveRpcTest` verifies a real exported receipt through the actual connector, including wrong-txid, tampered-receipt, and premature-finality rejection. It is skipped during normal builds and requires an explicit flag and receipt environment:

```bash
PARANO1D_RPC_URL=http://127.0.0.1:9601 \
PARANO1D_TXID=<transaction-id> \
PARANO1D_ADDRESS=<recipient-address> \
PARANO1D_RECEIPT_FILE=<receipt.hex> \
ROSEN_LIVE_PARANO1D=true \
./gradlew :rosen-connector-parano1d:test \
  --tests 'p2pgate.rosen.connector.parano1d.Parano1dLiveRpcTest' \
  -Drosen.liveParano1d=true
```

The live test also passed against a fresh local v1.1.0 chain synchronized to height 48, using a real payment receipt whose source block body had been pruned. JUnit recorded one executed test with no skips or failures.

Connector and mocked-HTTP tests cover valid evidence and digest bytes, malformed/oversized receipts, invalid Merkle proofs, noncanonical and unconfirmed receipts, missing summaries, wrong txid/event index, invalid/noncanonical addresses, wrong/duplicate recipients, underpayment/overpayment, missing headers, finality boundaries, stronger thresholds, replay, reorgs, RPC errors and health failures, read-only collection without signing, bearer authorization, and fresh wallet addresses. Embedded-PostgreSQL tests verify exact recovery of a maximum-size receipt, signed-watch fields, replay identity, and reorg transitions after restart.

Service tests cover terms commitments, fresh addresses across vaults, idempotent quote acceptance, endpoint validation, and read-only evidence behavior. Shared transport tests cover chunk limits, ordering, duplication, conflicts, digest failures, expiry, and maximum-size encrypted envelopes. The service/operator integration test additionally drops a worker after partial delivery, resubmits fresh encrypted chunks, and completes exactly one signed watch. `ServiceCommitExecutorTest` runs direct and paid-dispute settlement with Parano1d terms and canonical event digests through real AppKit transaction construction and interpreter/prover checks. A funded live-chain settlement requires separately authorized deployment and real payment vectors.

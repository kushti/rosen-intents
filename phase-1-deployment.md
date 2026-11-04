# Phase 1 — Deployment Tooling and Mainnet Execution

**Status:** implementation plan, 2026-10-25. Written for a fresh session: the
code context it needs is this file plus the acceptance gate below.
**Parent:** `phase-1-monero-oracle.md` §6 (runbook) and §8 (task list);
`monero-cash-to-xmr-plan.md` §4.
**Scope:** the remaining phase-1 gap — the deployment tooling (key ceremony,
NFT mint, oracle box creation) and the manual mainnet execution of the
runbook. All code lands in `~/ergo/intents`; p2pgate stays a read-only
reference (its tooling may be *run*, never modified).

**Pre-flight (both must pass before anything else):**

```
cd ~/ergo/intents && export JAVA_HOME=$HOME/.local/opt/jdk-17.0.20.1+1 \
  && ./gradlew :oracle-monero:test :monero-verifier:test :contracts:test \
  && python3 scripts/monero_vectors.py --check
```

---

## 1. Tooling to build

One new CLI in the existing `:monero-verifier` module (it already has
ergo-appkit, the keystore, and the poster). New file
`monero-verifier/src/main/kotlin/p2pgate/monero/verifier/Deploy.kt`, run via a
registered Gradle `JavaExec` task:

```
./gradlew :monero-verifier:deploy --args="<subcommand> ..."
```

### 1.1 `keygen`

```
deploy keygen --keystore <path> --label oracle|operator
```

- Draw a 32-byte secp256k1 secret with `SecureRandom`; reject 0 and `>= n`.
- Compute the compressed 33-byte public key (BouncyCastle
  `CustomNamedCurves`, the `DevOracle.publicKey` approach).
- Write the secret through the existing `Keystore.kt` (AES-256-GCM,
  PBKDF2-HMAC-SHA512 210k, `rw-------`). The passphrase comes from
  `ORACLE_KEYSTORE_PASS` or an interactive console prompt — never a CLI
  argument (it would land in shell history and `ps`).
- Print: the public key hex and the derived Ergo P2PK address (mainnet
  prefix). The address is what the operator funds before `deploy-oracle`.

Two keys are needed — **oracle** (signs oracle box spends only) and
**operator** (funds, mints, pays poster fees/top-ups). Two keystore files.
Keeping them separate means the oracle key never touches a funding
transaction.

### 1.2 `deploy-oracle`

```
deploy-oracle --operator-keystore <path> --oracle-keystore <path> \
  --node-url <url> [--chain-source explorer|node] [--explorer-url <url>] \
  [--poster-funding <nanoErg>] [--box-value <nanoErg>]
```

`--chain-source node` uses the node's `/blockchain/box/unspent/...`
endpoints (the node must have `extraIndex=true`); the default `explorer` uses
the explorer v1 API. Broadcast is always through the node. The two value
options default to 0.1 ERG poster funding and a 0.01 ERG oracle box; the
operator input must cover both plus the 0.002 ERG deploy fee and 0.001 ERG
minimum change, i.e. at least 0.113 ERG with the defaults (0.063 ERG with
`--poster-funding 50000000`).

One transaction does the mint and the box creation:

1. Load both keys; find the operator's ERG input boxes via node/explorer.
2. `ORACLE_NFT_ID = <first input box id>` (Ergo token-issuance rule — the
   minted token's id is the first input's box id; amount 1 makes it a
   singleton NFT).
3. Compile the vendored `oracle.es` (`:contracts`' `ContractCompiler`) with
   `ORACLE_KEY = <oracle pubkey>` and `ORACLE_NFT_ID` from step 2.
4. Build and sign with the operator key: output 0 = the oracle box (the
   compiled tree, `tokens(0) = (NFT, 1)`, value = nominal 0.01 ERG — matches
   the poster's top-up target), output 1 = change, standard miner fee.
5. Broadcast; wait for confirmation (poll the node).
6. Write/print the deployment descriptor:

```
ORACLE_NFT_ID=<32B hex>
ORACLE_BOX_ID=<32B hex>
ORACLE_ERGO_TREE_HEX=<hex>
```

`ORACLE_ERGO_TREE_HEX` is the serialized proposition bytes — the verifier's
`Poster` is configured with it and never compiles scripts itself.

No EIP-4 metadata: `oracle.es` checks token id and amount only.

### 1.3 `print-config`

Reads the keystore(s) and prints the public (non-secret) config block:
oracle pubkey, operator address, NFT id/box id if a deployment file exists.
No secret material, ever.

### 1.4 Tooling tests

Unit tests for what is testable offline: keygen rejects out-of-range scalars
and produces a pubkey that matches the keystore round-trip; the descriptor
format parses; `oracle.es` compiled with the produced constants matches the
`:contracts` fixture's shape (the NFT/key substitution is the same code path
`MoneroOracleSpec` exercises). The tx-building half is exercised on-chain in
§3 — do not mock mainnet.

---

## 2. Prerequisites (before execution)

| Need | Notes |
|---|---|
| `monerod` mainnet, synced | pin the version (phase-1 §4.1) |
| `monero-wallet-rpc` mainnet | throwaway wallet, no funds; serves `check_tx_proof` |
| Ergo node (preferred) | required for broadcast and height; with `ERGO_CHAIN_SOURCE=node` it also serves box lookup, so no explorer is needed |
| Ergo explorer | optional; only for box lookup with the default `ERGO_CHAIN_SOURCE=explorer` |
| Operator ERG | a few ERG at the operator address (box + fees + poster top-ups) |
| Pilot XMR | small capped amount [spec] — recommendation: ≤ 0.05 XMR |
| Seller wallet | `store-tx-info` enabled — verify `get_tx_key <txid>` returns after a send, or the proof step fails |
| Buyer subaddress | fresh Monero mainnet subaddress for the pilot deal |

Caps are the risk budget: this is one trusted key on mainnet, so the pilot
amounts stay small even though the code is tested.

---

## 3. Execution runbook

Every step records its output; abort and diagnose on any mismatch.

1. **Pre-flight gate** (top of this file).
2. **Key ceremony.** `deploy keygen` twice (oracle, operator). Record both
   public keys. Fund the operator address with at least 0.063 ERG (0.113 ERG
   with the default poster funding) and keep the funding tx id for the audit.
3. **Deploy the oracle.** `deploy-oracle` (use `--chain-source node` when the
   node has the address/token indexes, otherwise a reachable explorer); confirm
   the box on-chain; record the descriptor (NFT id, box id, tree hex).
4. **Configure and start the verifier.** Env per `phase-1-monero-oracle.md`
   §4.1 (`MONERO_NETWORK=mainnet`, daemon/wallet URLs,
   `ERGO_CHAIN_SOURCE=node`, `ERGO_NODE_URL`, keystore file + pass,
   `ORACLE_BOX_ID`, `ORACLE_ERGO_TREE_HEX`, `ORACLE_NFT_ID`,
   `CONFIRMATIONS_DEFAULT=10`, `WATCH_TOKEN`). Start; `GET /v1/health` must
   show zero Monero lag and wallet-RPC OK.
5. **Build the pilot deal terms.** With the `:oracle-monero` CLI:
   - `recipient-hash --address <buyer subaddress> --nonce <16B hex> --amount <piconero>`
   - `deal-v2 --nonce … --amount … --fiat-amount … --fiat-currency …
     --buyer <33B hex> --seller <33B hex> --expiry <unix> --recipient-hash …`
   → record the 140-byte terms and the `dealId`.
6. **Register the watch.** `POST /internal/watch` (bearer) with the terms
   hex, full address, amount, `expiresAt`. Expect `200 {dealId}`; a field
   mismatch must come back `422` naming the field.
7. **Pay.** Send the capped XMR amount from the seller wallet to the buyer
   subaddress. Verify `get_tx_key` works (proof availability).
8. **Prove.** `get_tx_proof <txid> <address>
   "p2pgate/monero-payment/v1:<dealId hex>"` (the 90-byte message; print it
   byte-exactly with
   `./gradlew :oracle-monero:run --args="proof-message --deal-id <64 hex>"`;
   do not assemble it by hand).
9. **Attest.** `POST /v1/attestations {dealId, txid, proof}` → expect `202`
   with `{confirmations, required}` until 10 confirmations, then `200
   {boxId}`. The attestation box's `R4` must equal `dealId` and it must carry
   the NFT.
10. **Vault release.** On the p2pgate checkout (unmodified), fund a vault
    with `R7 = ORACLE_NFT_ID` and USE collateral sized to the deal cap, then
    build the release with the attestation box as `CONTEXT.dataInputs(0)` and
    the seller co-signature (`:e2e` tooling or the backend's release
    builder). The seller receives the collateral.
11. **Redaction spot-check.** Verifier logs and `/v1/` responses contain the
    `dealId` and box id only — no address, proof, or txid.

### 3.1 Negative checklist (parent §4.3)

- wrong address / wrong amount / wrong txid / wrong message → rejected with
  the stable codes (`bad_proof`, `wrong_amount`, `tx_not_found`);
- below 10 confirmations → `202`, never an attestation;
- re-submit the same `(dealId, txid, proof)` → idempotent, no second
  attestation;
- a second attestation attempt for the same `dealId` → refused;
- release without the attestation box, and with a foreign box (same script,
  no NFT) → the vault rejects (p2pgate side);
- reorg: not inducible on mainnet — covered by the mocked-chain unit test
  (phase-1 §7.1.9); the 10-confirmation policy is the live mitigation.

### 3.2 Rollback and incident notes

- A wrong attestation can be rotated away (the oracle key spends the box,
  overwriting `R4`) — but a wrong *release* is irreversible, which is why
  caps exist. If anything looks wrong between steps 9 and 10, stop there.
- A `REORGED` alert after posting: treat the release as suspect, investigate
  before any further attestation.
- Keystore loss = oracle dead; the NFT stays on-chain but unspendable.
  Back up the keystore file (encrypted) and the passphrase separately.

---

## 4. Definition of done

The parent plan's phase-1 sentence, on mainnet: **a Monero payment produced
an Ergo attestation box that a p2pgate vault released against, with no view
key and no full address on chain** — plus the §3.1 negatives recorded and the
descriptor/configs stored for the next session.

---

## 5. Open questions

1. **Pilot caps** — the 0.05 XMR recommendation [spec] is a placeholder;
   confirm the real number before step 7.
2. **Deal-terms provenance** — in the pilot the terms are hand-built via CLI;
   phase 2 generates them in the backend. Note any friction the CLI flow
   shows.
3. **Poster fee source** — the operator keystore pays top-ups; confirm the
   operator and oracle are run by the same person in the pilot (they may be
   separated later).
4. **PostgreSQL** — still deferred; if the pilot runs more than a day, the
   in-memory watch store's restart behavior (re-registration required)
   becomes the thing to fix first.

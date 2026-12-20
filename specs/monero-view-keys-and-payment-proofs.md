# Monero View Keys and Payment Proofs: Current Model and Post-FCMP++ Changes

*Technical note for intent settlement and deposit verification.*

**Status:** source-review report, 2026-10-22. This is not a security audit or a protocol specification. It describes the current Monero wallet/proof model and the FCMP++ design as documented and implemented in the repositories listed in §11. No Monero or FCMP++ code was modified.

**Scope:** how Monero view keys work today; how to prove that a transaction paid a given address; what FCMP++ changes; whether FCMP++ provides a replacement payment proof; and what an intent/settlement system should rely on.

---

## 1. Executive summary

- A Monero address is a pair of public keys: `A = aG` for viewing and `B = bG` for spending. The private view key `a` is an **incoming view key**. It detects and decrypts outputs sent to the address, but it cannot spend them.
- A payment is not sent “to `A`” directly. The sender uses ECDH with `A` to derive a shared secret, then creates a one-time output key from that secret and the address’s spend key `B`.
- A **transaction proof** (`get_tx_proof` / `check_tx_proof`) is the standard way to prove that a specific transaction paid a specific address. It proves knowledge of the transaction secret or the private view key, binds the transaction ID and a message, and lets the verifier scan the transaction for outputs to the address.
- A transaction proof can be created by the sender (`OutProof`, using the transaction secret key) or by the recipient (`InProof`, using the private view key). The verifier needs only the transaction ID, the full address, the message, and the proof.
- FCMP++ changes the input/spend proof, not the ECDH output derivation. Existing addresses and incoming view keys continue to work for existing outputs, which have `y = 0` in the new output-key form `O = xG + yT`.
- FCMP++ adds an optional **outgoing view key** `x` for new-style addresses whose public spend key is `B' = xG + yT`. Sharing `x` (together with the incoming view key) lets an auditor identify outputs and compute key images, but does not allow spending because `y` is still required.
- For historical outputs, `y = 0`, so `x` is the full spend key. Sharing `x` for an old address is equivalent to sharing spending authority and must not be done.
- The FCMP++ paper does not define a new payment-proof protocol. The existing ECDH-based transaction-proof concept should be adaptable to FCMP++, but there is no production FCMP++ payment-proof implementation and no standardized post-FCMP++ `InProof`/`OutProof` format yet.
- A SAL proof or membership proof is **not** a payment proof. SAL proves authorization and linkability for the sender’s input; the membership proof proves the input is in the output set. Neither proves that a payment was made to a recipient address.
- If the requirement is “prove that a payment was made to public key `A`,” the practical answer is: obtain the full address `(A, B)`, the transaction ID, and a transaction proof. Do not share the private view key merely to prove one payment.
- For an intent/settlement system, treat the transaction proof as an off-chain receipt bound to a unique invoice/message, and verify it against the full address and a confirmation policy. View-key disclosure is an audit capability, not a per-payment proof.

---

## 2. Notation and current address model

A standard Monero address contains:

```text
A = aG    public view key
B = bG    public spend key
```

where:

- `a` is the private view key,
- `b` is the private spend key,
- `G` is the Edwards25519 base point.

The address encodes `(A, B)` plus a network byte and checksum. The private view key is often the only private key exported for a watch-only wallet. The spend key is required to sign transactions.

### 2.1 Subaddresses

A subaddress `(A_i, B_i)` is derived from the same wallet keys:

```text
B_i = B + Hs(a || major || minor)G
A_i = aB_i
```

The private spend key for the subaddress is:

```text
b_i = b + Hs(a || major || minor)
```

The same private view key `a` scans all subaddresses. A subaddress has its own spend key and its own public view key, but it does not require a separate view key.

### 2.2 Integrated addresses

An integrated address is a standard address plus an 8-byte payment ID. The view key still scans the address; the payment ID is encrypted into the transaction. This is separate from the view-key/payment-proof question and is not covered further here.

---

## 3. How incoming view keys work today

### 3.1 Sender side

The sender samples a random transaction secret `r` and publishes a transaction public key:

```text
R = rG
```

For a standard address, the shared secret is:

```text
D = rA = aR
```

For a single subaddress destination, Monero uses:

```text
R = rB_i
D = rA_i = r(aB_i) = a(rB_i)
```

Multiple destinations use additional transaction keys, one per destination.

The sender then derives the output key from `D` and the recipient’s spend public key:

```text
P = Hs(D || output_index)G + B
```

The amount is encrypted under a key derived from `D`, and the output carries a view tag to speed up scanning.

### 3.2 Recipient side

The recipient computes:

```text
D = aR
```

Then, for each output:

```text
P - Hs(D || output_index)G == B
```

If the equality holds, the output belongs to the address. The recipient decrypts the amount and can spend the output with:

```text
x_i = Hs(D || output_index) + b
```

For a subaddress, `B` and `b` are replaced by `B_i` and `b_i`.

### 3.3 What the private view key provides

The private view key `a` provides:

- detection of incoming outputs,
- amount decryption,
- scanning of the main address and all subaddresses,
- watch-only wallet functionality,
- creation of inbound transaction proofs.

### 3.4 What the private view key does not provide

The private view key does **not** provide:

- spending authority,
- the ability to compute key images by itself,
- a general outgoing-payment view,
- a proof that a specific payment was made, unless it is used to construct a transaction proof or is disclosed directly.

A watch-only wallet can see incoming funds but cannot sign. In particular, without the spend key it cannot compute:

```text
x_i = Hs(D || i) + b
```

and therefore cannot compute the key image `x_i · HashToPoint(P)`.

---

## 4. Proving a payment today: Monero transaction proofs

### 4.1 What the proof proves

Monero’s transaction proof is a Schnorr-style proof of knowledge of a value `r` satisfying one of two relations:

```text
R = rG    and    D = rA       (standard address)
```

or:

```text
R = rB    and    D = rA       (subaddress)
```

Here:

- `R` is the transaction public key,
- `A` is the recipient’s public view key,
- `B` is the recipient’s public spend key,
- `D = rA` is the shared secret used to derive the output.

For an inbound proof, the same relation is instantiated with the private view key `a` and the transaction public key: the proof demonstrates that the transaction public key and the shared secret are linked by `a`.

The proof binds:

```text
prefix_hash = H(transaction_id || message)
```

so the proof is specific to one transaction and one message. The message can contain an invoice number, a nonce, or a challenge.

### 4.2 Sender proof vs recipient proof

| Proof | Creator | Secret used | Purpose |
|---|---|---|---|
| `OutProofV2` | Sender | Transaction secret `r` | Prove that the sender paid the address |
| `InProofV2` | Recipient | Private view key `a` | Prove that the address received the payment |

The recipient does not need the spend key to produce an inbound proof. The sender does not need the recipient’s private view key to produce an outbound proof.

### 4.3 Verification

The verifier supplies:

```text
transaction ID
full address (A, B)
message
proof
```

and runs `check_tx_proof`. The verifier:

1. Fetches the transaction and checks its hash.
2. Parses the transaction public key(s).
3. Verifies the Schnorr proof.
4. Reconstructs the shared secret `D`.
5. Derives the expected output keys and scans the transaction for outputs belonging to `(A, B)`.
6. Returns the amount received, whether the transaction is in the pool, and the confirmation count.

The verifier does not need the private view key or the spend key.

### 4.4 What a transaction proof establishes

A valid transaction proof establishes:

- the transaction paid the full address `(A, B)`,
- the amount received by that address,
- the transaction is the one identified by the transaction ID,
- the proof is bound to the supplied message,
- the payment can be checked without disclosing the private view key.

### 4.5 What it does not establish

A transaction proof does **not** establish:

- the identity of the sender,
- that the payment is still unspent,
- that the presenter owns the recipient wallet,
- that the recipient will not spend the funds elsewhere,
- that the transaction is finalized beyond the confirmation policy of the verifier.

It proves the payment, not the identity or intent of either party. If the proof must be bound to a person or session, include a challenge/nonce in the message or require a separate signature from the recipient.

### 4.6 Privacy of the proof

A transaction proof reveals the shared secret for that transaction to the verifier, allowing the verifier to identify and decrypt the outputs to the specified address. This is the intended disclosure: the verifier learns the amount paid to that address.

Do **not** disclose the private view key just to prove one payment. The private view key reveals every incoming payment to the address and all of its subaddresses, including historical payments.

The sender’s transaction secret can also be sensitive. Sharing the transaction key may allow more of the transaction’s outputs to be inspected than a purpose-built proof. Prefer `get_tx_proof` over raw key disclosure.

### 4.7 Why a public key `A` alone is insufficient

A payment is not made to a single public key. The address is `(A, B)`, and the on-chain output is a one-time key derived from the shared secret and `B`. An observer who knows only `A` cannot determine which outputs belong to the address, and cannot verify the amount.

To verify a payment proof, the verifier needs:

```text
full address (A, B)
transaction ID
proof or private key material
```

If only `A` is available, obtain `B` from the address. If only the spend key `B` is available, obtain the view key `A` and the address encoding. “Payment to public key A” is normally shorthand for “payment to the address containing A.”

---

## 5. What FCMP++ changes

### 5.1 New output key definition

FCMP++ defines the output key as:

```text
O = xG + yT
```

where `T` is a new independent generator. The linking-tag generator remains:

```text
I = HashToPoint(O)
```

and the key image/linking tag remains:

```text
L = xI
```

For all historical outputs, `y = 0`, so:

```text
O = xG
L = xI
```

Existing addresses, existing outputs, and existing key images therefore continue to work. FCMP++ does not require a sweep of ordinary outputs merely to spend them after the upgrade.

### 5.2 Incoming view keys remain

FCMP++ separates the membership proof from spend authorization and linkability, but the output-side ECDH construction is unchanged. A recipient still computes:

```text
D = aR
P = Hs(D || i)G + B
```

and the private view key still detects and decrypts incoming outputs.

The membership proof and SAL proof are input-side proofs. They do not replace the ECDH output derivation and do not change how a recipient scans a payment.

### 5.3 New optional address key layout

FCMP++ enables an optional new address key layout:

```text
B' = xG + yT
```

where:

- `x` is the **outgoing view key**,
- `y` is the effective private spend key,
- `B'` is the public spend key placed in the address.

The incoming view key `a` / public view key `A` remains. The address still consists of two points and is indistinguishable from an ordinary address on-chain.

For an output sent to `(A, B')`:

```text
P = Hs(D || i)G + B'
  = (x + Hs(D || i))G + yT
```

The output-specific spend component is:

```text
x_i = x + Hs(D || i)
```

and the key image is:

```text
L = x_i · I
```

The `y` term is not part of the key image, but it is still required for the SAL proof and therefore for spending.

### 5.4 Why `x` is an outgoing view key

An auditor who has:

- the incoming view key `a`, and
- the outgoing view key `x`

can:

- scan outputs to the address,
- derive each `x_i`,
- compute the key images `L = x_iI`,
- see outgoing payments and spent status.

The auditor cannot spend because it does not know `y`.

This is the new functionality described by the FCMP++ paper: “outgoing view keys, a new private key which enables calculating linking tags for scanned outputs without possession of the private key.”

### 5.5 Historical outputs do not support outgoing view keys

For historical outputs, `y = 0`, so:

```text
B = xG
```

That makes `x` the full spend key. Sharing `x` for an old address hands over spending authority. The FCMP++ paper is explicit that outgoing view keys require `y` to be unknown to the party receiving `x`, which is not true for historical outputs.

Outgoing view keys therefore apply to the new `y ≠ 0` key format. They are an optional wallet change, not a property of all Monero outputs after the fork.

### 5.6 Adoption and address encoding

The FCMP++ paper says:

- addresses do not need modification for basic FCMP++,
- existing addresses continue to work,
- outgoing view keys require wallet-internal changes,
- wallets must design a format for sharing `x`,
- wallets must publish addresses with public spend key `xG + yT` instead of `xG`,
- this is optional and can be adopted by a subset of wallets without affecting on-chain privacy.

There is no production Monero wallet standard for outgoing view key sharing, backup, recovery, or revocation at the time of this report.

---

## 6. What FCMP++ does not provide: a payment proof

FCMP++ adds two input-side proofs:

1. **Membership proof:** the spent output tuple is in the full output set.
2. **SAL proof:** the spender knows the private keys and published the correct key image.

Neither proof says anything about the recipient address. In particular:

- a membership proof proves that the sender’s input exists,
- a SAL proof proves that the sender may spend it and that the key image is well-formed,
- neither proves that a specific transaction paid address `(A, B)`.

The FCMP++ paper does not specify a new `InProof`/`OutProof` format, and the current prototype code does not implement a post-FCMP++ payment-proof protocol.

### 6.1 The likely post-FCMP++ payment-proof construction

The existing transaction proof is based on the ECDH relation, not on CLSAG:

```text
R = rG
D = rA
P = Hs(D || i)G + B
```

FCMP++ keeps the ECDH output derivation and the transaction public key model, so the same proof concept should be adaptable:

- the sender can prove knowledge of `r`,
- the recipient can prove knowledge of `a`,
- the verifier can derive `D` and scan outputs for `(A, B)`,
- the proof can bind the FCMP++ transaction ID and message.

For a new `B' = xG + yT` address, the proof and verifier must use `B'` as the spend public key when deriving and scanning the output. The proof relation itself still only needs `R`, `A`, and `D`; the `T` term is in `B'`.

This is a natural extension, not a deployed feature. It needs:

- a versioned proof format for FCMP++ transactions,
- wallet support for the new address key layout,
- verifier support for the new output derivation and tree-era transaction format,
- tests for standard addresses, subaddresses, and `y ≠ 0` addresses,
- review of any privacy changes.

Do not assume current `get_tx_proof`/`check_tx_proof` commands will work unchanged after an FCMP++ activation.

### 6.2 Outgoing view key is not a single-payment proof

An outgoing view key is an audit credential. It gives broad visibility:

- with `a` and `x`, the holder can identify outputs and key images,
- without `a`, `x` alone does not identify which outputs belong to the address,
- without `y`, the holder cannot spend.

It is not a compact proof about one transaction, and disclosing it reveals far more than a transaction proof. Use a transaction proof for a specific payment.

**Terminology warning:** the current `monero-oxide` wallet has an internal field called `outgoing_view_key` that seeds transaction-key generation for payment proofs (`monero-oxide/wallet/src/send/tx_keys.rs`). That is not the FCMP++ outgoing view key `x` described above. The names overlap, but the key material and purpose are different.

---

## 7. Practical guidance

### 7.1 If you need a proof today

Use a transaction proof:

```text
get_tx_proof <txid> <address> <message>
```

- Sender: generate an outbound proof with the transaction key.
- Recipient: generate an inbound proof with the private view key.
- Verifier: run `check_tx_proof <txid> <address> <message> <proof>`.

Give the verifier:

```text
txid
full address (A, B)
message / invoice / challenge
proof
```

Check the returned amount and confirmation count against the invoice.

### 7.2 If you only have “public key A”

Request the full address. A Monero address is `(A, B)`. If `A` is the public view key, `B` is still needed to identify outputs. If `A` is being used as a generic name for the address, use the address string instead.

### 7.3 If you need to prove a payment after FCMP++

- For historical `y = 0` addresses: the same ECDH proof concept should carry over; wait for wallet support for the FCMP++ transaction format.
- For new `B' = xG + yT` addresses: require a payment-proof implementation that commits to `B'` and handles the `T` term.
- Do not substitute a SAL proof, membership proof, or outgoing view key for a payment proof.

### 7.4 If you need ongoing auditing rather than one payment

A view-only wallet with `a` can monitor incoming payments. A new-style outgoing view key `x` can additionally let an auditor compute key images if the wallet supports it.

This is an operational audit arrangement, not a per-payment proof. It should be scoped, time-bounded where possible, and never used for historical `y = 0` addresses where `x` is the spend key.

### 7.5 Privacy checklist

- Do not share the private view key to prove one payment.
- Prefer a transaction proof over raw tx-key disclosure.
- Bind the proof to a unique invoice/message to prevent replay.
- Treat a transaction proof as a payment receipt, not as identity proof.
- For FCMP++ new-style addresses, do not share `x` unless broad outgoing visibility is intended.
- Verify the transaction against a trusted node or independent source; a proof binds the txid, but confirmation status depends on the chain view.

---

## 8. Relevance to intent settlement

A cross-chain or same-chain intent system that accepts Monero deposits needs an off-chain deposit proof because Monero does not publish recipient addresses or amounts on-chain in a directly verifiable form.

A workable deposit flow is:

1. The intent creates a unique invoice ID or nonce.
2. The payer sends to the full Monero address `(A, B)`.
3. The payer or recipient produces a transaction proof with the invoice message.
4. The verifier checks the proof against the txid, full address, and message.
5. The verifier applies a confirmation policy before crediting the intent.

Properties:

- The verifier does not need the private view key.
- The proof can be stored and re-checked later.
- The invoice binding prevents one payment proof from being reused for another intent.
- The proof does not prove sender identity; if the intent requires it, add an authenticated sender signature or an attested off-chain identity.

FCMP++ does not remove the need for this receipt. It changes the sender-side proof and adds optional outgoing audit keys, but it does not add a recipient-address field to the chain and does not define a new payment-proof protocol.

For a post-FCMP++ deployment, the intent verifier will need an FCMP++-aware proof verifier. The current ECDH proof is the right model to port, but the implementation and proof versioning are still open work.

---

## 9. Open questions

1. **Exact FCMP++ payment-proof format.** Will `InProof`/`OutProof` be extended, or will a new proof type be introduced? How is the FCMP++ transaction prefix hashed into the proof?
2. **New address key format.** How are `xG + yT` addresses encoded, shared, backed up, and recovered? How do subaddresses interact with `y`?
3. **Outgoing view key lifecycle.** What is the sharing format, scope, revocation, and recovery model for `x`? How does a wallet avoid accidentally sharing `x` for a `y = 0` output?
4. **Subaddresses under FCMP++.** Do new-style subaddresses use a per-subaddress `y`, a shared `y`, or another derivation? This is not settled by the high-level paper.
5. **Verifier support.** Which wallets/libraries will implement FCMP++ transaction proofs, and how will proof versions be negotiated?
6. **Confirmation policy.** What confirmation depth should an intent verifier require for FCMP++ payments, especially given the 10-block tree lag and reorg handling?
7. **Audit status.** The FCMP++ composition has been reviewed, but post-FCMP++ wallet/payment-proof code is not production code and has no dedicated payment-proof audit.
8. **Terminology.** “Public key A” is ambiguous. In Monero notation `A` is usually the public view key, while an address is `(A, B)`. Any proof requirement should name the full address.

---

## 10. Bottom line

For a payment proof today:

```text
full address (A, B)
+ transaction ID
+ message/invoice
+ get_tx_proof / check_tx_proof
```

The private view key is for scanning, not for proving a single payment. A transaction proof lets a verifier confirm the payment without receiving the private view key.

FCMP++ keeps the incoming view-key model for existing addresses and historical `y = 0` outputs. It adds an optional outgoing view key `x` for new `B' = xG + yT` addresses. That key supports auditing and key-image computation when combined with the incoming view key, but it does not permit spending and is not a per-payment proof.

The post-FCMP++ payment proof is therefore an adaptation of the existing ECDH-based transaction proof, not a property of the FCMP++ membership or SAL proofs. That adaptation is still unspecified and unimplemented in production.

---

## 11. Source references

### Monero source

| Topic | Path |
|---|---|
| Transaction proof generation/verification | `src/crypto/crypto.cpp`, `src/crypto/crypto.h` |
| Wallet `get_tx_proof` / `check_tx_proof` | `src/wallet/wallet2.cpp` |
| Output scanning and amount decoding | `wallet2::check_tx_key_helper`, `src/wallet/wallet2.cpp` |
| Subaddress key derivation | `src/device/device_default.cpp` |
| Transaction public key for single subaddress destination | `src/cryptonote_core/cryptonote_tx_utils.cpp` |
| Output key derivation | `src/cryptonote_core/cryptonote_tx_utils.cpp`, `src/crypto/crypto.cpp` |

### FCMP++

| Topic | Source |
|---|---|
| FCMP++ paper | `kayabaNerve/fcmp-plus-plus-paper`, especially “New Output Key Definition”, “Outgoing View Keys”, “Forward Secrecy”, “Integration” |
| SAL implementation | `monero-oxide/ringct/fcmp++/src/sal/mod.rs` |
| Legacy-compatible SAL multisig | `monero-oxide/ringct/fcmp++/src/sal/legacy_multisig.rs` |
| Shared-`y` SAL multisig | `monero-oxide/ringct/fcmp++/src/sal/multisig.rs` |
| Wallet tx-key derivation / payment-proof note | `monero-oxide/wallet/src/send/tx_keys.rs` |
| C++ SAL multisig prototype | `UkoeHB/monero:f_stage_multisig` |

### Local reports

| Topic | Path |
|---|---|
| Post-FCMP++ multisig status and audit assessment | `~/crypto/monero/post-fcmp++-multisig-report.md` |
| This report | `~/ergo/intents/specs/monero-view-keys-and-payment-proofs.md` |

---

## 12. Caveats

- This report is based on source inspection and public design material, not on a deployed FCMP++ network.
- The FCMP++ payment-proof section describes a natural extension of the existing ECDH proof, not an implemented protocol.
- The outgoing view key is an optional FCMP++ wallet feature, not a current Monero standard.
- “Payment to public key A” is technically “payment to an address containing A”; the full address and a transaction proof are required.
- Do not treat the SAL or membership proof as a substitute for a recipient payment proof.

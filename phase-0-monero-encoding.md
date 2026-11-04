# Phase 0 — Monero Payment Encoding and Test Vectors

**Status:** implemented, 2026-10-24. The Kotlin module, Python cross-check, and
frozen vectors exist and the acceptance commands pass; the location differs from
the original plan — the module lives in `~/ergo/intents`, not `~/ergo/p2pgate`
(see §5.1).
**Parent plan:** `monero-cash-to-xmr-plan.md` §3.
**Scope:** pin the byte-level Monero payment encoding used by the p2pgate cash→XMR
oracle (phases 1–2) and by the intents attestation quorum (phase 4).
**Out of scope:** contracts, the verifier service, Monero daemon calls, proof
verification. Phase 0 produces the normative formats, a reference encoder, and
static vectors that every later component consumes.

---

## 1. Definition of done

- A normative spec (this file, promoted to `monero-encoding.md` or kept as the
  reference section) with every byte, length, domain separator and endianness
  fixed.
- A Kotlin reference implementation in `~/ergo/intents/oracle-monero/` that
  decodes/encodes Monero addresses and computes every hash.
- An independent Python cross-check that produces the same bytes.
- A frozen vector set covering addresses, hashes, messages, events and deal
  terms.
- The p2pgate v1 USDT `dealId` vector is unchanged; the XMR v2 vector is new.
- No Monero daemon, no network access, and no private keys in the tests.

A reviewer must be able to recompute every vector from this document without
reading the Kotlin code.

---

## 2. Domain separators and versions

All domain strings are ASCII, no NUL terminator, no length prefix. The domain is
part of the hashed bytes; bumping it is a new format.

| Constant | ASCII value | Length | Used for |
|---|---|---|---|
| `MONERO_ADDRESS_DOMAIN` | `ergo-intent/monero-address/v1` | 29 | intents `address_hash` (invoice salt) |
| `MONERO_EVENT_DOMAIN` | `ergo-intent/monero-event/v1` | 27 | intents `eventId` |
| `MONERO_PAYMENT_MSG` | `ergo-intent/monero-payment/v1:` | 30 | intents proof message prefix |
| `RECIPIENT_DOMAIN` | `ergo-intent/monero-recipient/v1` | 31 | `recipientHash` (deal-nonce + amount salt) |
| `P2PGATE_PAYMENT_MSG` | `p2pgate/monero-payment/v1:` | 26 | p2pgate proof message prefix |

**Why two address domains.** The intents hash is salted with a 32-byte
`invoice_id`; the recipient hash is salted with the 16-byte `dealNonce` and the
deal amount. Distinct domains prevent any cross-protocol interpretation of the
same bytes. Do not reuse `ergo-intent/monero-address/v1` for the recipient hash.
(The recipient domain was `p2pgate/monero-recipient/v1` until 2026-10-24;
renamed when the oracle implementation moved into this repo, owner decision,
and the amount was added to the preimage at the same time.)

**Versions.** `version = 1` covers the current ECDH transaction proof and the
encodings in this document. A future FCMP++ proof format is `version = 2`; the
event layout does not otherwise change.

---

## 3. Monero address decoding

**Pinned source.** The base58 block sizes and network prefixes below are checked
against the local `~/crypto/monero` source at commit `8340be5e9` (describe:
`v0.18.0.0-2841-g8340be5e9`). Re-check these constants when the pinned Monero
version changes.

### 3.1 Binary layout

A Monero address decodes to:

```
standard / subaddress (69 bytes):
  network_prefix   1 byte
  public_view_key 32 bytes   (A)
  public_spend_key 32 bytes  (B)
  checksum         4 bytes

integrated (77 bytes):
  network_prefix   1 byte
  public_view_key 32 bytes
  public_spend_key 32 bytes
  payment_id       8 bytes
  checksum         4 bytes
```

Integrated addresses are decoded for negative tests but **rejected by the
pool** in phase 1. The accepted form is 69 bytes.

The checksum is the first 4 bytes of **Keccak-256** over all preceding bytes:

```
checksum = keccak256(address_bytes[0 .. len-4])[0 .. 4]
```

The prefix is a Monero varint (`get_varint_data(tag)`), not a raw byte. All
supported tags are below 128, so the encoded prefix is one byte and the address
is 69 bytes. The decoder must reject a tag that would consume more than one
byte or is unknown.

Keccak-256 is not SHA3-256. In Kotlin use BouncyCastle
`org.bouncycastle.crypto.digests.KeccakDigest(256)`, not
`MessageDigest.getInstance("SHA3-256")`.

### 3.2 Monero base58

Monero uses a block-wise base58, **not** Bitcoin's whole-string base58. The
alphabet is the Bitcoin alphabet:

```
123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz
```

Encoding works on 8-byte big-endian blocks. Each full block becomes 11 base58
characters. The final block of `n` bytes becomes:

| `n` | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 |
|---|---|---|---|---|---|---|---|---|---|
| chars | 0 | 2 | 3 | 5 | 6 | 7 | 9 | 10 | 11 |

Leading zero bytes are encoded as leading `1` characters; the decoder must
reject non-canonical padding (a block that decodes to fewer bytes than the
block size, or a value that does not fit). A standard Bitcoin base58 library
will not work; implement the block algorithm and test every block size.
The block-size table is confirmed against `src/common/base58.cpp` lines 49–50
in the local Monero source (`encoded_block_sizes`).

### 3.3 Network prefixes

Confirmed against the local Monero source (`src/cryptonote_config.h`, lines
232–234, 274–276 and 289–291); re-check when the pinned Monero version changes:

| Network | Standard | Integrated | Subaddress |
|---|---|---|---|
| mainnet | 18 | 19 | 42 |
| testnet | 53 | 54 | 63 |
| stagenet | 24 | 25 | 36 |

The decoder returns `(network, kind, address_bytes)`. `kind` is `standard` or
`subaddress` for accepted addresses; `integrated` is rejected by the pool.

### 3.4 Validation rules

- Input is the base58 string only; reject whitespace and non-alphabet
  characters.
- Decode to 69 or 77 bytes; other lengths are invalid.
- The prefix must map to a known network and kind; reject unknown prefixes.
- Recompute the checksum; reject a mismatch.
- Return the full 69-byte value, including the prefix and checksum. The hash
  commits to the network and checksum, not just the two keys.
- Reject integrated addresses before they reach the oracle watch set.

---

## 4. Hash definitions

### 4.1 Intents address hash

```
address_hash = blake2b256(
    MONERO_ADDRESS_DOMAIN            // 29 bytes
    || address_bytes                 // 69 bytes, prefix + A + B + checksum
    || invoice_id                    // 32 bytes
)
```

`invoice_id` is 32 random bytes chosen when the trade is agreed. The same
address with a different invoice produces a different hash; the chain cannot
link two intents to the same address.

v1 always includes the salt. Do not add an unsalted address-only mode under
the same domain; an unsalted pool mode would need a distinct domain and a new
format version.

`addressHash` and `recipientHash` reject `kind = INTEGRATED`; only the 69-byte
standard/subaddress form is hashable.

### 4.2 Recipient hash

```
recipient_hash = blake2b256(
    RECIPIENT_DOMAIN                 // 31 bytes
    || address_bytes                 // 69 bytes
    || deal_nonce                    // 16 bytes
    || amount_piconero               // 8 bytes, big-endian u64
)
```

`deal_nonce` comes from the deal terms. The `dealId` includes
`recipient_hash`, so the salt cannot be the `dealId` (circular). The amount is
in the preimage (owner decision, 2026-10-24): the hash then commits to the full
payment expectation — address, nonce and amount — so a watch-set entry cannot
be rebound to a different amount without changing every derived value. The
oracle's watch set stores the full address and the nonce; the oracle recomputes
`recipient_hash` and compares it with the deal terms before attesting.

### 4.3 Proof messages

Intents:

```
message = MONERO_PAYMENT_MSG || lowercase_hex(invoice_id)
        = "ergo-intent/monero-payment/v1:" || 64 hex chars
        // 94 bytes, ASCII
```

p2pgate:

```
message = P2PGATE_PAYMENT_MSG || lowercase_hex(deal_id)
        = "p2pgate/monero-payment/v1:" || 64 hex chars
        // 90 bytes, ASCII
```

The message is passed byte-for-byte to `get_tx_proof` and `check_tx_proof`.
No newline, no NUL, no uppercase hex. Monero's proof binds
`H(txid || message)`, so a proof cannot be replayed against another invoice or
deal.

### 4.4 Intents event

```
event_bytes =
    MONERO_EVENT_DOMAIN              // 27 bytes
    || u8 version                    // 1 = current ECDH proof
    || u8 event_type                 // 1 = monero_payment
    || u8 network                    // 0 mainnet, 1 stagenet, 2 testnet
    || 32B address_hash              // §4.1
    || 32B invoice_id
    || 32B txid                      // hex-decoded, no byte reversal
    || u64 amount_piconero           // big-endian, 1 XMR = 10^12 piconero
    || u64 block_height              // big-endian, inclusion height

eventId = blake2b256(event_bytes)
```

Total: 27 + 1 + 1 + 1 + 32 + 32 + 32 + 8 + 8 = **142 bytes**.

| Offset | Length | Field |
|---|---|---|
| 0 | 27 | `MONERO_EVENT_DOMAIN` |
| 27 | 1 | `version` |
| 28 | 1 | `event_type` |
| 29 | 1 | `network` |
| 30 | 32 | `address_hash` |
| 62 | 32 | `invoice_id` |
| 94 | 32 | `txid` |
| 126 | 8 | `amount_piconero` |
| 134 | 8 | `block_height` |

Rules:

- `network` must match the address prefix and the decoder's network.
- `txid` is the 32-byte hex-decoded value of the daemon/wallet txid string.
  Do **not** reverse the bytes, and do not mix an explorer's display order with
  the daemon's string. The verifier passes the same string to
  `check_tx_proof`.
- `amount_piconero` is the amount received by the address in that transaction,
  not the transaction's total output. It is **unsigned** 64-bit; use
  `ULong`/`BigInteger`, not a signed `Long` (the Monero supply in piconero
  exceeds `Long.MAX_VALUE`). It must be greater than zero; a zero-value
  payment event is rejected by the builder.
- `block_height` is the inclusion height. The confirmation count is **not** in
  the event; it is time-dependent and enforced before signing.
- `version` and `event_type` are hashed; changing either changes `eventId`.

### 4.5 p2pgate deal terms v2 (XMR)

USDT stays on deal-terms v1. XMR uses v2:

```
version         1 byte    0x02
deal_nonce     16 bytes
asset           1 byte    0x03 = XMR
src_chain_id    1 byte    0x03 = Monero
amount          8 bytes   piconero, big-endian
fiat_amount     8 bytes   big-endian
fiat_currency   3 bytes   ASCII, e.g. "USD"
buyer_pubkey   33 bytes   compressed secp256k1
seller_pubkey  33 bytes   compressed secp256k1
quote_expiry    4 bytes   uint32 Unix seconds, big-endian
recipient_hash 32 bytes   §4.2

dealId = blake2b256(serialization)
```

Total: 1 + 16 + 1 + 1 + 8 + 8 + 3 + 33 + 33 + 4 + 32 = **140 bytes**.

| Offset | Length | Field |
|---|---|---|
| 0 | 1 | `version` = `0x02` |
| 1 | 16 | `deal_nonce` |
| 17 | 1 | `asset` = `0x03` |
| 18 | 1 | `src_chain_id` = `0x03` |
| 19 | 8 | `amount` (piconero) |
| 27 | 8 | `fiat_amount` |
| 35 | 3 | `fiat_currency` |
| 38 | 33 | `buyer_pubkey` |
| 71 | 33 | `seller_pubkey` |
| 104 | 4 | `quote_expiry` |
| 108 | 32 | `recipient_hash` |

The first 108 bytes are exactly the v1 layout with `version=0x02`; the
`recipient_hash` is appended at offset 108. This makes the v2 encoder a strict
extension of the v1 field order, not a reshuffle.

Rules:

- The full Monero address is **not** in the serialization; only
  `recipient_hash`.
- `asset=0x03` and `src_chain_id=0x03` are reserved for XMR; do not reuse them
  for another chain. The p2pgate `deal-protocol.md` v1 table already reserves
  asset `0x03`; phase 2 adds the v2 section and the `src_chain_id=0x03` row.
- `amount` and `fiat_amount` are **unsigned** 64-bit; encode with `ULong` or
  `BigInteger` and pad to 8 bytes. Do not use signed `Long`. `amount` must be
  greater than zero; `fiat_amount` may be zero only for a free/promotional
  deal, which the business layer decides.
- The v2 layout is XMR-only for now. A future USDT v2 can add a recipient hash
  under a different chain-specific domain; do not reuse
  `ergo-intent/monero-recipient/v1`.
- The vault stores only `dealId`; no vault change is needed.
- The oracle's R4 is `dealId`; the vault checks `R4 == vault.R4`.

---

## 5. Reference implementation

### 5.1 Location

New Gradle module in the intents repo (owner decision, 2026-10-24 — the original
plan placed it in `~/ergo/p2pgate`; it was moved to `~/ergo/intents` to keep the
phase-0 deliverable self-contained):

```
~/ergo/intents/
  settings.gradle.kts             (Gradle root: rootProject "intents")
  gradlew, gradlew.bat, gradle/   (wrapper, copied from p2pgate)
  scripts/monero_vectors.py       (the Python reference, §7)
  oracle-monero/
    build.gradle.kts
    src/main/kotlin/p2pgate/monero/
      MoneroBase58.kt
      Keccak256.kt
      MoneroAddress.kt
      Hashes.kt
      ProofMessage.kt
      Event.kt
      DealTermsV2.kt
      Cli.kt
    src/main/kotlin/p2pgate/dealprotocol/
      Blake2b256.kt               (vendored from p2pgate @ f2b7aef)
      DealTerms.kt                (vendored from p2pgate @ f2b7aef)
    src/test/kotlin/p2pgate/monero/
      TestVectors.kt              (JSON vector loader)
      MoneroBase58Test.kt
      MoneroAddressTest.kt
      HashesTest.kt
      EventTest.kt
      DealTermsV2Test.kt
    src/test/resources/vectors/
      monero-vectors.json
```

The module has no dependency on the backend; the backend and the buyer app
depend on it. Use BouncyCastle only for Keccak-256. BLAKE2b is the **vendored**
pure-Kotlin `p2pgate.dealprotocol.Blake2b256` (byte-identical copy, same
package), so the hash matches the v1 deal terms and the ErgoScript
`blake2b256` exactly. A Gradle dependency on p2pgate's `:apps:core:dealprotocol`
was rejected: a composite build would drag p2pgate's Android/AGP modules into
every intents build. The vendored files carry a header noting the source
commit; the independent Python vectors are the normative check against drift.

**Relationship to the existing `DealTerms` class.** The p2pgate v1 encoder
(`apps/core/dealprotocol/.../DealTerms.kt`) stays untouched: version 1, 108
bytes, `Long`-based u64 validation. It is the USDT path. The XMR v2 encoder is a
new `DealTermsV2` class in `oracle-monero`; it adds `recipientHash` and uses
unsigned 64-bit amounts. The legacy v1 vector test uses the vendored
`DealTerms` copy. Phase 2 can promote the v2 class into p2pgate's `dealprotocol`
(or re-export it) without changing the wire format.

### 5.2 API surface

```kotlin
data class MoneroAddressInfo(
    val network: Network,        // MAINNET, STAGENET, TESTNET
    val kind: AddressKind,       // STANDARD, SUBADDRESS, INTEGRATED
    val bytes: ByteArray         // 69 or 77 bytes, including checksum
)

fun decodeAddress(s: String): MoneroAddressInfo
fun addressHash(info: MoneroAddressInfo, invoiceId: ByteArray): ByteArray
fun recipientHash(
    info: MoneroAddressInfo,
    dealNonce: ByteArray,
    amountPiconero: ULong
): ByteArray
fun proofMessage(invoiceId: ByteArray): String
fun dealProofMessage(dealId: ByteArray): String
fun eventBytes(
    address: MoneroAddressInfo,
    version: Int, eventType: Int,
    invoiceId: ByteArray, txid: ByteArray,
    amountPiconero: ULong, blockHeight: ULong
): ByteArray
fun eventId(...): ByteArray

// Canonical v2 terms: `DealTermsV2(...).encode()` is exactly 140 bytes and
// `.dealId` is blake2b256 of those bytes.
class DealTermsV2(...)
```

All u64 fields are unsigned. The builder rejects values outside `[0, 2^64-1]`
and pads to exactly 8 bytes; it never uses signed `Long` arithmetic.

`eventBytes` derives both `network` and `address_hash` from the decoded
`address`; it does not accept a raw network byte. This makes a
network/prefix mismatch unrepresentable. The CLI may expose a network check,
but the library API does not.

### 5.3 CLI

```
./gradlew :oracle-monero:run --args="decode --address <addr>"
./gradlew :oracle-monero:run --args="address-hash --address <addr> --invoice <hex>"
./gradlew :oracle-monero:run --args="recipient-hash --address <addr> --nonce <hex> --amount <piconero>"
./gradlew :oracle-monero:run --args="event --address <addr> --invoice <hex> --txid <hex> --amount <piconero> --height <n>"
./gradlew :oracle-monero:run --args="deal-v2 --nonce <hex> --amount <piconero> --fiat-amount <n> --fiat-currency USD --buyer <hex> --seller <hex> --expiry <unix> --recipient-hash <hex>"
```

Output JSON, lowercase hex, no addresses in logs by default.

---

## 6. Test vectors

### 6.1 Vector file

The vectors live in one file,
`oracle-monero/src/test/resources/vectors/monero-vectors.json`, with:

```json
{
  "format": 1,
  "generatedBy": "scripts/monero_vectors.py",
  "moneroVersion": "v0.18.0.0-2841-g8340be5e9",
  "addresses": [ ... ],
  "hashes": [ ... ],
  "messages": [ ... ],
  "events": [ ... ],
  "dealTerms": [ ... ]
}
```

Every vector has `name`, `input`, `expected`, and for negative cases an
`error` code. All hex is lowercase. No private keys, seeds, or view keys.

### 6.2 Address vectors

| Name | Input | Expected |
|---|---|---|
| `mainnet-standard` | mainnet standard address | 69 bytes, network mainnet, kind standard |
| `mainnet-subaddress` | mainnet subaddress | 69 bytes, mainnet, subaddress |
| `stagenet-standard` | stagenet standard | 69 bytes, stagenet, standard |
| `stagenet-subaddress` | stagenet subaddress | 69 bytes, stagenet, subaddress |
| `testnet-standard` | testnet standard | 69 bytes, testnet, standard |
| `integrated-mainnet` | integrated address | 77 bytes, kind integrated, pool rejects |
| `bad-checksum` | mutated address | error `bad_checksum` |
| `bad-base58` | invalid character | error `bad_base58` |
| `unknown-prefix` | valid checksum, tag 99 | error `unknown_prefix` |
| `wrong-network` | valid testnet address on a mainnet pool | policy error `wrong_network`, not a decoder error |
| `truncated` | shortened address | error `bad_length` |
| `whitespace` | address with spaces/newline | error `bad_base58` |

Generate the real addresses with a Monero stagenet wallet (CLI or GUI) if one
is available. If no wallet binary is installed, use an offline Monero wallet
library (for example `monero-python`) or addresses from the Monero test suite;
record the generation method in the vector file. Do not hand-craft keys.
Include the decoded 69-byte hex for each valid vector.

### 6.3 Base58 block vectors

Encode/decode blocks of 1–8 bytes, including:

- all-zero block;
- single leading zero byte;
- maximum value for each block size;
- non-canonical padding that must be rejected.

These vectors test the block algorithm directly; they do not need a Monero
address.

### 6.4 Hash vectors

For each valid address and a fixed salt:

- `recipientHash` with a fixed 16-byte nonce;
- `addressHash` with a fixed 32-byte invoice;
- changing one address byte changes the hash;
- changing the nonce/invoice changes the hash;
- the same address under two invoices gives different hashes.

Primitive vectors:

- BLAKE2b-256 of empty string and `"abc"`;
- Keccak-256 of empty string and `"abc"`;
- the Keccak checksum of each valid address.

### 6.5 Message vectors

- Fixed invoice → exact 94-byte ASCII string.
- Fixed dealId → exact 90-byte ASCII string.
- Assert lowercase hex, no newline, no NUL.
- Assert the message contains the full 64 hex chars.

### 6.6 Event vectors

Four full events:

- mainnet, standard address, amount 1 XMR;
- stagenet, subaddress, amount 0.123456789012 XMR;
- testnet, standard address, amount 1 piconero;
- u64 boundary, amount `2^63` (above `Long.MAX_VALUE`) to catch signed
  overflow. The encoder must accept it; the oracle policy may reject it as an
  unrealistic deal.

For each: `event_bytes` (142 bytes hex) and `eventId`.

Mutation tests: flip one bit in each field (version, type, network,
address_hash, invoice, txid, amount, height) and assert `eventId` changes.
Network/address-prefix mismatch must be rejected by the event builder.

### 6.7 Deal-terms vectors

- Two XMR v2 vectors with different nonces/amounts/currencies.
- One USDT v1 vector generated with `p2pgate.dealprotocol.DealTerms` (not the
  v2 encoder) to prove the legacy `dealId` is unchanged.
- A vector where `recipient_hash` does not match the address/nonce; the
  builder must reject it.
- Assert the 140-byte serialization contains neither the ASCII address nor the
  69-byte address bytes.

---

## 7. Independent cross-check

Write `scripts/monero_vectors.py` (Python 3, in the intents repo) that:

- decodes the addresses with an independent Monero base58 implementation;
- validates the Keccak checksum;
- computes BLAKE2b-256 with `hashlib.blake2b(digest_size=32)`;
- computes Keccak-256 with `pycryptodome` or `eth-hash`;
- builds the event bytes and deal terms exactly as §4;
- writes the JSON vector files and a `sha256` of each file.

The Kotlin tests read the JSON and assert every expected value. The Python
script must not import the Kotlin code; it is the independent implementation.

To avoid circular vectors:

- addresses come from a real Monero stagenet wallet or an offline wallet
  library (public data only); the generation method is recorded;
- the Python script and the Kotlin module are written independently from the
  same spec;
- a mismatch is a spec bug, not a test to update silently.

---

## 8. Test matrix

### 8.1 Base58

- 8.1.1. Encode/decode a 1-byte block; expected 2 chars.
- 8.1.2. 2-byte block → 3 chars.
- 8.1.3. 3-byte block → 5 chars.
- 8.1.4. 4-byte block → 6 chars.
- 8.1.5. 5-byte block → 7 chars.
- 8.1.6. 6-byte block → 9 chars.
- 8.1.7. 7-byte block → 10 chars.
- 8.1.8. 8-byte block → 11 chars.
- 8.1.9. Leading zero bytes round-trip.
- 8.1.10. Non-canonical padding rejected.
- 8.1.11. Invalid alphabet character rejected.
- 8.1.12. Empty input rejected for an address.

### 8.2 Addresses

- 8.2.1. Mainnet standard round-trips to the same string.
- 8.2.2. Mainnet subaddress round-trips.
- 8.2.3. Stagenet standard/subaddress round-trip.
- 8.2.4. Testnet standard round-trips.
- 8.2.5. Integrated address decodes to 77 bytes but the pool rejects it.
- 8.2.6. Bad checksum rejected.
- 8.2.7. Wrong length rejected.
- 8.2.8. Unknown prefix rejected.
- 8.2.9. Whitespace rejected.
- 8.2.10. The decoded bytes are 69 bytes and include prefix + checksum.

### 8.3 Hashes and messages

- 8.3.1. `recipientHash` matches the vector.
- 8.3.2. `addressHash` matches the vector.
- 8.3.3. Different nonce → different `recipientHash`.
- 8.3.4. Different invoice → different `addressHash`.
- 8.3.5. Proof message is exactly 94 bytes (intents).
- 8.3.6. Proof message is exactly 90 bytes (p2pgate).
- 8.3.7. Message is lowercase ASCII, no newline/NUL.
- 8.3.8. BLAKE2b/Keccak primitive vectors match.

### 8.4 Event and deal terms

- 8.4.1. `event_bytes` is 142 bytes.
- 8.4.2. `eventId` matches the vector.
- 8.4.3. One-bit mutation in each field changes `eventId`.
- 8.4.4. Network/address-prefix mismatch rejected.
- 8.4.5. `dealTermsV2` is 140 bytes.
- 8.4.6. `dealIdV2` matches the vector.
- 8.4.7. USDT v1 `dealId` vector unchanged.
- 8.4.8. Serialization contains no full address or ASCII address.
- 8.4.9. `recipientHash` mismatch rejected by the builder.
- 8.4.10. A u64 amount above `Long.MAX_VALUE` encodes as 8 unsigned bytes, not
  as a negative value.
- 8.4.11. The v1 `DealTerms` decoder rejects 140-byte v2 bytes; the v2 decoder
  rejects 108-byte v1 bytes.
- 8.4.12. Version/length confusion is rejected: v2 bytes with version `0x01`,
  and v1 bytes with version `0x02`.

### 8.5 Cross-language

- 8.5.1. Kotlin and Python produce identical bytes for every vector.
- 8.5.2. The JSON `sha256` matches the checked-in vectors.
- 8.5.3. No test requires network access or a Monero daemon.

---

## 9. Risks

| Risk | Consequence | Mitigation |
|---|---|---|
| Bitcoin base58 used instead of Monero block base58 | addresses decode incorrectly; every hash wrong | block algorithm + per-size tests + round-trip |
| SHA3-256 used instead of Keccak-256 | checksums fail on all real addresses | BouncyCastle `KeccakDigest`, known vectors |
| Txid byte order mixed | event ids differ between attestors; proofs still verify but events never aggregate | pin daemon hex, no reversal, vector |
| Domain separator drift between languages | hashes differ | one spec, Python cross-check, frozen vectors |
| p2pgate v1/v2 deal-term confusion | USDT dealIds change or XMR deals get the wrong layout | version byte, legacy vector, builder rejects unknown versions |
| Test vectors generated by the implementation under test | circular tests pass while the spec is wrong | independent Python implementation, real wallet addresses |
| Full address leaks into the deal terms | privacy loss | serialization test asserts no address bytes; only `recipientHash` |
| Integrated address accepted | deprecated, longer payload, wrong hash | explicit reject before the watch set |
| Non-canonical base58 accepted | two strings map to the same bytes; replay/ambiguity | canonical decoder rejects non-canonical padding |

---

## 10. Open questions

1. **Recipient domain.** Resolved 2026-10-24 (owner decision): the domain is
   `ergo-intent/monero-recipient/v1`, not `p2pgate/monero-recipient/v1` — the
   oracle implementation lives in this repo, and the amount is in the preimage.
2. **Recipient salt.** `dealNonce` (no circularity) plus the deal amount. The
   nonce is already unique per deal; the amount binds the payment expectation.
3. **v2 deal-terms scope.** XMR-only (recommended) vs all assets. USDT stays
   v1 until there is a reason to change it.
4. **Event height width.** `u64` (recommended for alignment) vs `u32` (enough
   for Monero). The event is off-chain; either works.
5. **Event network byte.** Keep it (recommended, self-describing) even though
   the address prefix already implies the network. The builder must reject a
   mismatch.
6. **Txid order.** Pin the daemon's hex string and no reversal (recommended).
   Do not use an explorer's display order.
7. **Amount semantics.** Exact equality (recommended) vs at-least. Exact
   prevents partial/multi-tx ambiguity.
8. **Checksum in the hash.** Include the full 69-byte address, including the
   checksum (recommended). It commits to the network and validates the encoding.
9. **Vector location.** Normative layouts in this document; executable JSON in
   the intents `oracle-monero` module; a SHA-256 pinned here. A copy in
   `~/ergo/intents/vectors/monero/` is optional.
10. **Payment ID.** Do not add a separate field; the invoice/`dealId` is bound
    through the proof message. Integrated addresses are rejected.

---

## 11. Task list

| Day | Task | Output |
|---|---|---|
| 1 | Finalize domains, layouts, and this document | `phase-0-monero-encoding.md`, reviewed |
| 2 | Implement Keccak-256, Monero base58, address decode/encode | `MoneroBase58.kt`, `Keccak256.kt`, `MoneroAddress.kt`, tests |
| 3 | Implement hashes, messages, event, deal terms v2, CLI | `Hashes.kt`, `Event.kt`, `DealTermsV2.kt`, `Cli.kt`, tests |
| 4 | Independent Python cross-check; generate vectors | `scripts/monero_vectors.py`, JSON vectors, SHA-256 |
| 5 | Freeze vectors; update parent plan and `monero-oracle.md` | reviewed PR; no open encoding questions |

### Acceptance commands

```
cd ~/ergo/intents
./gradlew :oracle-monero:test
python3 scripts/monero_vectors.py --check
```

Both must pass from a clean checkout, with no network access.

---

## 12. What phase 0 does not decide

- The verifier's confirmation depth (phase 1; default 10).
- The oracle's key management (phase 1).
- The p2pgate UX and quote model (phase 2).
- The aggregate provenance mechanism (phase 4).
- Whether the intents event uses the thin payload or the fat payload
  (`monero-oracle.md` §3.4); phase 0 fixes the event bytes, not the aggregate
  register choice.

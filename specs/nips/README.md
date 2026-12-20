# Vendored Nostr NIPs

Reference copies of the Nostr Implementation Possibilities (NIPs) used or
referenced by Rosen Intents.

Source: <https://github.com/nostr-protocol/nips>
Pinned commit: `6de9d2415411fbaf8f6fa808eb0332d643392479`
Retrieved: 2026-12-21

The files below are copied verbatim from the upstream repository. Treat
`specs/rosen-offchain.md` as the local profile: it defines which events,
kinds, tags, and encryption forms this protocol permits, even where the
upstream NIPs allow more.

| File | NIP | Status in this repo | Main implementation / reference |
|---|---|---|---|
| [01.md](01.md) | NIP-01: Basic protocol flow | Implemented | `rosen-offchain/.../nostr/NostrEvent.kt`, `NostrGateway.kt`; regular and addressable kinds in `ProtocolEnvelope.kt` |
| [17.md](17.md) | NIP-17: Private direct messages | Reference only | `specs/rosen-offchain.md` §5 cites kind `10050` inbox-relay advertisement. Gift wrapping here uses NIP-59 directly with ephemeral kind `21059` or offline kind `1059`. |
| [40.md](40.md) | NIP-40: Expiration timestamp | Implemented | `PrivateNostrMessenger.kt`, `Nip59.kt` (`expiration` tag); `NostrGateway.kt` |
| [42.md](42.md) | NIP-42: Authentication of clients to relays | Implemented | `nostr/Nip42.kt`, `NostrGateway.kt` |
| [44.md](44.md) | NIP-44: Encrypted payloads | Implemented | `nostr/Nip44.kt` |
| [59.md](59.md) | NIP-59: Gift wrap | Implemented | `nostr/Nip59.kt`, `PrivateNostrMessenger.kt` |
| [65.md](65.md) | NIP-65: Relay list metadata | Reference only | `specs/rosen-offchain.md` §5 cites kind `10002` relay-list advertisement. |

Notes:

- The `kind 13` seal and kind `1059`/`21059` gift wraps come from NIP-59, not
  NIP-13 (proof of work); NIP-13 is not used.
- NIP-90, NIP-34, and NIP-99 are mentioned only as background precedents in
  `seed/rosen-intents-draft-2.md` and are not used by the implementation.
- To refresh these files, fetch from the upstream repository at a new pinned
  commit and update this README's commit and retrieval date.

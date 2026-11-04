// Ported from ~/ergo/p2pgate/contracts/src/main/kotlin/p2pgate/contracts/ContractParams.kt @ f2b7aef (2026-10-13); package unchanged.
// Trimmed 2026-10-25: the vault action codes and timeout/maturation constants
// left with the vault scripts (they are not needed by the Monero oracle).
package p2pgate.contracts

/** Network prefixes for script compilation. */
object ContractParams {

    /** Ergo network prefix for script compilation: 0x00 mainnet, 0x10 testnet. */
    const val NETWORK_PREFIX_MAINNET: Byte = 0x00
    const val NETWORK_PREFIX_TESTNET: Byte = 0x10
}

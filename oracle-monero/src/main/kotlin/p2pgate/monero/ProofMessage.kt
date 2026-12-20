package p2pgate.monero

/**
 * Rosen proof messages for `get_tx_proof` / `check_tx_proof`
 * (`specs/monero-implementation.md` §3.1): the ASCII domain prefix plus lowercase
 * deal-id hex. No newline, no NUL, no uppercase hex. The message is 94 bytes.
 */
object ProofMessage {

    const val INTENT_PREFIX = "ergo-intent/monero-payment/v1:"

    fun proofMessage(invoiceId: ByteArray): String {
        require(invoiceId.size == Hashes.INVOICE_ID_SIZE) {
            "invoiceId must be ${Hashes.INVOICE_ID_SIZE} bytes, got ${invoiceId.size}"
        }
        return INTENT_PREFIX + invoiceId.toHex()
    }
}

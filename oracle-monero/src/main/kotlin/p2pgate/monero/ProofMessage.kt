package p2pgate.monero

/**
 * Proof messages for `get_tx_proof` / `check_tx_proof`
 * (`phase-0-monero-encoding.md` §4.3): the ASCII domain prefix plus the
 * lowercase hex of the salt. No newline, no NUL, no uppercase hex. The
 * intents message is 94 bytes; the p2pgate message is 90 bytes.
 */
object ProofMessage {

    const val INTENT_PREFIX = "ergo-intent/monero-payment/v1:"
    const val P2PGATE_PREFIX = "p2pgate/monero-payment/v1:"

    fun proofMessage(invoiceId: ByteArray): String {
        require(invoiceId.size == Hashes.INVOICE_ID_SIZE) {
            "invoiceId must be ${Hashes.INVOICE_ID_SIZE} bytes, got ${invoiceId.size}"
        }
        return INTENT_PREFIX + invoiceId.toHex()
    }

    fun dealProofMessage(dealId: ByteArray): String {
        require(dealId.size == Hashes.INVOICE_ID_SIZE) {
            "dealId must be ${Hashes.INVOICE_ID_SIZE} bytes, got ${dealId.size}"
        }
        return P2PGATE_PREFIX + dealId.toHex()
    }
}

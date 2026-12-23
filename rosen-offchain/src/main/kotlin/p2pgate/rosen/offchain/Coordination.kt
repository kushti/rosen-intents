package p2pgate.rosen.offchain

/** Defines acceptable evidence report heights for collection and contract verification. */
object ReportHeightPolicy {
    const val CONTRACT_MAX_AGE = RosenContractTiming.REPORT_MAX_AGE
    const val DEFAULT_COLLECTION_AGE = 2L

    fun acceptable(proposed: Long, current: Long, commitHeight: Long, collectionAge: Long = DEFAULT_COLLECTION_AGE): Boolean =
        proposed >= commitHeight && proposed <= current && current - proposed in 0..collectionAge

    fun acceptableForContract(proposed: Long, current: Long, commitHeight: Long, maxAge: Long = CONTRACT_MAX_AGE): Boolean =
        proposed >= commitHeight && proposed <= current && current - proposed <= maxAge
}

data class ConflictRecord(val key: String, val firstId: String, val conflictingId: String)

/** Detects conflicting pre-deal terms and payment evidence sharing the same coordination key. */
class BoardConflictIndex {
    private val preDeals = mutableMapOf<String, String>()
    private val payments = mutableMapOf<String, String>()

    @Synchronized
    fun preDeal(vaultId: ByteArray, nonce: Long, dealId: ByteArray): ConflictRecord? {
        val key = "${vaultId.toHex()}:$nonce"
        return detect(preDeals, key, dealId.toHex())
    }

    @Synchronized
    fun payment(poolId: ByteArray, dealId: ByteArray, reportKind: Int, eventDigest: ByteArray, reportHeight: Long): ConflictRecord? {
        val key = "${poolId.toHex()}:${dealId.toHex()}:$reportKind"
        return detect(payments, key, "${eventDigest.toHex()}:$reportHeight")
    }

    private fun detect(index: MutableMap<String, String>, key: String, id: String): ConflictRecord? {
        val previous = index.putIfAbsent(key, id)
        return if (previous != null && previous != id) ConflictRecord(key, previous, id) else null
    }
}

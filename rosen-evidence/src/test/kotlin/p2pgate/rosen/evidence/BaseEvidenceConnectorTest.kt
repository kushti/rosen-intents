package p2pgate.rosen.evidence

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.testing.*
import p2pgate.rosen.offchain.*

class BaseEvidenceConnectorTest {
    @Test
    fun `registration validates kind expiry terms deal asset and conflicts`() = runTest {
        val terms = terms()
        val connector = TestConnector(terms, InMemoryEvidenceWatchStore())
        assertEquals("reportKind", (connector.register(watchRequest(terms, ADDRESS).copy(reportKind = 2)) as RegisterResult.Invalid).field)
        assertEquals("expiresAt", (connector.register(watchRequest(terms, ADDRESS).copy(expiresAt = 100)) as RegisterResult.Invalid).field)
        assertEquals("minConfirmations", (connector.register(watchRequest(terms, ADDRESS).copy(minConfirmations = 0)) as RegisterResult.Invalid).field)
        assertEquals("encodedTerms", (connector.register(watchRequest(terms, ADDRESS).copy(encodedTerms = byteArrayOf(1))) as RegisterResult.Invalid).field)
        assertEquals("untracked_deal", (connector.register(watchRequest(terms.withNonce(1), ADDRESS)) as RegisterResult.Invalid).field)
        val invalidAssetTerms = terms.changed(sourceAsset = ByteArray(32) { 9 }, destinationAsset = ByteArray(32) { 9 })
        assertEquals("asset", (TestConnector(invalidAssetTerms, InMemoryEvidenceWatchStore()).register(watchRequest(invalidAssetTerms, ADDRESS)) as RegisterResult.Invalid).field)
        val invalidAddressTerms = terms.changed(serviceDepositAddress = ByteArray(32) { 8 })
        assertEquals("addressCommitment", (TestConnector(invalidAddressTerms, InMemoryEvidenceWatchStore()).register(watchRequest(invalidAddressTerms, ADDRESS)) as RegisterResult.Invalid).field)
        assertTrue(connector.register(watchRequest(terms, ADDRESS)) is RegisterResult.Registered)
        assertEquals(RegisterResult.Conflict, connector.register(watchRequest(terms, ADDRESS).copy(expiresAt = 20_000)))
    }

    @Test
    fun `pending replay locator and signer failures follow watch state`() = runTest {
        val terms = terms()
        val store = InMemoryEvidenceWatchStore()
        val connector = TestConnector(terms, store)
        connector.register(watchRequest(terms, ADDRESS))
        val request = evidenceRequest(terms, LOCATOR)
        // Only connectors that say so take several payments for one deal.
        val set = request.copy(payments = listOf(EvidenceProof(LOCATOR, null), EvidenceProof(LOCATOR.copy(eventIndex = 2), null)))
        assertEquals("multi_payment_unsupported", (connector.attest(set) as AttestOutcome.Rejected).reason)
        assertEquals("multi_payment_unsupported", (connector.collect(set) as Evaluation.Rejected).reason)
        assertEquals("bad_locator", (connector.attest(evidenceRequest(terms, LOCATOR.copy(transactionId = "01"))) as AttestOutcome.Rejected).reason)
        assertEquals(AttestOutcome.Pending(0, 1), connector.attest(request))
        assertEquals("locator_conflict", (connector.attest(evidenceRequest(terms, LOCATOR.copy(eventIndex = 2))) as AttestOutcome.Rejected).reason)
        connector.evaluation = Evaluation.Accepted(100, "block", ByteArray(32) { 7 })
        assertTrue(connector.attest(request) is AttestOutcome.Accepted)
        assertEquals("already_signed", (connector.attest(request) as AttestOutcome.Rejected).reason)

        val other = terms.withNonce(1)
        val otherConnector = TestConnector(other, store)
        otherConnector.register(watchRequest(other, ADDRESS))
        assertEquals("replay", (otherConnector.attest(evidenceRequest(other, LOCATOR)) as AttestOutcome.Rejected).reason)
    }

    @Test
    fun `expiry signer rejection and reorg prevent signing`() = runTest {
        val terms = terms()
        val store = InMemoryEvidenceWatchStore()
        val connector = TestConnector(terms, store)
        connector.register(watchRequest(terms, ADDRESS).copy(expiresAt = 150))
        assertEquals("expired", (connector.attest(evidenceRequest(terms, LOCATOR)) as AttestOutcome.Rejected).reason)

        val second = terms.withNonce(2)
        val rejecting = TestConnector(second, store, rejectSigning = true)
        assertTrue(rejecting.register(watchRequest(second, ADDRESS)) is RegisterResult.Registered)
        rejecting.evaluation = Evaluation.Accepted(100, "block", ByteArray(32) { 7 })
        assertEquals("paused", (rejecting.attest(evidenceRequest(second, LOCATOR)) as AttestOutcome.Rejected).reason)
        assertTrue(store.find("test", second.dealId.toHex(), 0)?.eventDigest == null)

        val third = terms.withNonce(3)
        val current = TestConnector(third, store)
        assertTrue(current.register(watchRequest(third, ADDRESS)) is RegisterResult.Registered)
        current.evaluation = Evaluation.Accepted(100, "block", ByteArray(32) { 7 })
        val accepted = current.attest(evidenceRequest(third, LOCATOR)) as AttestOutcome.Accepted
        current.blocks[100] = ChainBlockRef(100, "reorged")
        current.checkReorgs()
        assertTrue(!current.isCurrent(accepted.stamp))
        assertEquals("reorged", (current.attest(evidenceRequest(third, LOCATOR)) as AttestOutcome.Rejected).reason)
    }

    @Test
    fun `read only collection persists evidence without calling signer`() = runTest {
        val terms = terms()
        val store = InMemoryEvidenceWatchStore()
        val connector = TestConnector(terms, store, rejectSigning = true)
        connector.evaluation = Evaluation.Accepted(100, "block", ByteArray(32) { 7 })
        assertTrue(connector.register(watchRequest(terms, ADDRESS)) is RegisterResult.Registered)
        val collected = connector.collect(evidenceRequest(terms, LOCATOR))
        assertTrue(collected is Evaluation.Accepted)
        val watch = store.find("test", terms.dealId.toHex(), 0)
        assertEquals(EvidenceWatchStatus.SIGNED, watch?.status)
        val stamp = p2pgate.rosen.offchain.nostr.PaymentStamp(
            "04".repeat(32), "03".repeat(32), terms.dealId.toHex(), 0, "07".repeat(32), "100", 0, "00".repeat(65),
        )
        assertTrue(connector.isCurrent(stamp))
        connector.blocks[100] = ChainBlockRef(100, "reorged")
        connector.checkReorgs()
        assertTrue(!connector.isCurrent(stamp))
    }

    private fun terms() = conformanceTerms(1, ChainRecipient.commitment("test", 1, 1, ByteArray(32) { 1 }, 0, ADDRESS_BYTES, 100_000))

    private class TestConnector(
        terms: RosenDealTerms,
        store: EvidenceWatchStore,
        rejectSigning: Boolean = false,
    ) : BaseEvidenceConnector("test", 1, "testnet", conformanceIndexer(terms), store,
        if (rejectSigning) RejectingSigner else AcceptingSigner(), 1) {
        var evaluation: Evaluation = Evaluation.Pending(100, "block", 0, 1)
        val blocks = mutableMapOf(100L to ChainBlockRef(100, "block"))

        override fun assetIdBytes(): ByteArray = ByteArray(32)
        override suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray =
            ChainRecipient.commitment(chainKey, wireChainId, fieldTag, vaultId, nonce, ADDRESS_BYTES, amount)
        override suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation = evaluation
        override suspend fun currentBlock(height: Long): ChainBlockRef? = blocks[height]
        override suspend fun headHeight(): Long = 101
    }

    private object RejectingSigner : RosenPaymentSigner {
        override fun attest(request: PaymentRequest): OperatorResult<p2pgate.rosen.offchain.nostr.PaymentStamp> = OperatorResult.Rejected("paused")
    }

    private companion object {
        const val ADDRESS = "test-address"
        val ADDRESS_BYTES = ADDRESS.encodeToByteArray()
        val LOCATOR = EventLocator("ab".repeat(32), 1)
    }
}

private fun RosenDealTerms.changed(
    nonce: Long = this.nonce,
    serviceDepositAddress: ByteArray = this.serviceDepositAddress,
    sourceAsset: ByteArray = this.sourceAsset,
    destinationAsset: ByteArray = this.destinationAsset,
    receivingAddress: ByteArray = this.receivingAddress,
): RosenDealTerms = RosenDealTerms(
    vaultId, nonce, sourceChain, sourceAsset, sourceAddress, serviceDepositAddress, backupRecipientHash,
    sourceAmount, destinationChain, destinationAsset, receivingAddress, minimumReceiveAmount, signedAt,
    sourcePoolId, destinationPoolId, payoutAmount, maxDisputeNanoErg,
)

private fun RosenDealTerms.withNonce(newNonce: Long): RosenDealTerms {
    val commitment = ChainRecipient.commitment("test", 1, 1, vaultId, newNonce, "test-address".encodeToByteArray(), sourceAmount)
    return changed(nonce = newNonce, serviceDepositAddress = commitment, receivingAddress = commitment)
}

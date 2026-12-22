package p2pgate.monero.verifier

import java.math.BigInteger
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.BytesListValue
import p2pgate.rosen.offchain.BytesValue
import p2pgate.rosen.offchain.DeploymentManifest
import p2pgate.rosen.offchain.LongsValue
import p2pgate.rosen.offchain.OperatorResult
import p2pgate.rosen.offchain.PaymentRequest
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenMonero
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.RosenToken
import p2pgate.rosen.offchain.TrackedDeal
import p2pgate.rosen.offchain.nostr.PaymentStamp

class RosenMoneroPipelineSpec {
    private val txid = "9e".repeat(32)
    private val proof = "proof-for-tests"
    private val poolId = ByteArray(32) { 2 }

    @Test
    fun `valid Rosen Monero payment produces a RIP1 stamp and stays redacted`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.daemon.txs[txid] = DaemonTx(txid, 1990, false)
        h.daemon.headers[1990] = DaemonBlockHeader(1990, "ef".repeat(32))
        val outcome = h.pipeline.attest(dealId, txid, proof, 1000, 1000, 1_800_000_000)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(outcome)
        assertEquals(0, outcome.stamp.reportKind)
        assertEquals(dealId, outcome.stamp.dealId)
        assertEquals(h.lastRequest?.eventDigest?.toHex(), outcome.stamp.eventDigest)
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
        h.log.lines.forEach { line ->
            assertTrue(!line.contains(TestSupport.MAINNET_1) && !line.contains(txid) && !line.contains(proof))
        }
    }

    @Test
    fun `overpayment is accepted with the committed amount in the event digest`() = runBlocking {
        val h = Harness()
        h.wallet.result = TxProofResult(good = true, inPool = false, received = 1_000_000_000_001uL)
        val dealId = h.register()
        h.daemon.txs[txid] = DaemonTx(txid, 1990, false)
        h.daemon.headers[1990] = DaemonBlockHeader(1990, "ef".repeat(32))
        val outcome = h.pipeline.attest(dealId, txid, proof, 1000, 1000, 1_800_000_000)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(outcome)
        val expectedEvent = p2pgate.monero.Event.eventBytes(
            MoneroAddressForTests.decode(TestSupport.MAINNET_1), 1, 1,
            hexToBytes(dealId), hexToBytes(txid), 1_000_000_000_000uL, 1990uL,
        )
        assertEquals(p2pgate.monero.Event.eventId(expectedEvent).toHex(), outcome.stamp.eventDigest)
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
    }

    @Test
    fun `wrong address commitment and unconfirmed payment are rejected without signing`() = runBlocking {
        val h = Harness()
        val invalid = h.pipeline.register(this@RosenMoneroPipelineSpec.terms(MoneroAddressForTests.decode(TestSupport.MAINNET_1), ByteArray(32) { 1 }).encode(), TestSupport.MAINNET_2, 0, 1_900_000_000, null, 1_800_000_000)
        assertIs<RosenMoneroPipeline.RegisterResult.Invalid>(invalid)
        assertEquals("addressCommitment", invalid.field)

        val dealId = h.register()
        h.daemon.txs[txid] = DaemonTx(txid, 1995, false)
        h.daemon.headers[1995] = DaemonBlockHeader(1995, "ef".repeat(32))
        val pending = h.pipeline.attest(dealId, txid, proof, 1000, 1000, 1_800_000_000)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Pending(5, 10), pending)
        assertEquals(RosenWatchStatus.CONFIRMING, h.store.find(dealId)?.status)
    }

    @Test
    fun `txid cannot back a second Rosen deal and reorg cancels pending signature`() = runBlocking {
        val h = Harness()
        val first = h.register()
        h.daemon.txs[txid] = DaemonTx(txid, 1990, false)
        h.daemon.headers[1990] = DaemonBlockHeader(1990, "ef".repeat(32))
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.pipeline.attest(first, txid, proof, 1000, 1000, 1_800_000_000))
        val second = h.register(nonce = 1)
        val replay = h.pipeline.attest(second, txid, proof, 1000, 1000, 1_800_000_000)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("replay"), replay)

        h.daemon.headers[1990] = DaemonBlockHeader(1990, "00".repeat(32))
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.REORGED, h.store.find(first)?.status)
    }

    @Test
    fun `bad and in-pool proofs are rejected without signing`() = runBlocking {
        listOf(
            TxProofResult(good = false, inPool = false, received = 1_000_000_000_000uL),
            TxProofResult(good = true, inPool = true, received = 1_000_000_000_000uL),
        ).forEach { result ->
            val h = Harness()
            h.wallet.result = result
            val dealId = h.register()
            val outcome = h.pipeline.attest(dealId, txid, proof, 1000, 1000, 1_800_000_000)
            assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("bad_proof"), outcome)
            assertEquals(null, h.lastRequest)
        }
    }

    @Test
    fun `underpayment unknown transaction and malformed txid are rejected without signing`() = runBlocking {
        val wrongAmount = Harness()
        wrongAmount.wallet.result = TxProofResult(good = true, inPool = false, received = 999_999_999_999uL)
        val wrongAmountDeal = wrongAmount.register()
        assertEquals(
            RosenMoneroPipeline.AttestOutcome.Rejected("wrong_amount"),
            wrongAmount.pipeline.attest(wrongAmountDeal, txid, proof, 1000, 1000, 1_800_000_000),
        )
        assertEquals(RosenWatchStatus.REJECTED, wrongAmount.store.find(wrongAmountDeal)?.status)
        assertEquals(null, wrongAmount.lastRequest)

        val unknownTransaction = Harness()
        val unknownTransactionDeal = unknownTransaction.register()
        assertEquals(
            RosenMoneroPipeline.AttestOutcome.Rejected("tx_not_found"),
            unknownTransaction.pipeline.attest(unknownTransactionDeal, txid, proof, 1000, 1000, 1_800_000_000),
        )
        assertEquals(null, unknownTransaction.lastRequest)

        val malformedTxid = Harness()
        val malformedTxidDeal = malformedTxid.register()
        assertEquals(
            RosenMoneroPipeline.AttestOutcome.Rejected("bad_txid"),
            malformedTxid.pipeline.attest(malformedTxidDeal, "not-a-txid", proof, 1000, 1000, 1_800_000_000),
        )
        assertEquals(null, malformedTxid.lastRequest)
    }

    @Test
    fun `expired watch is rejected without signing`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        val outcome = h.pipeline.attest(dealId, txid, proof, 1000, 1000, 1_900_000_000)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("expired"), outcome)
        assertEquals(RosenWatchStatus.EXPIRED, h.store.find(dealId)?.status)
        assertEquals(null, h.lastRequest)
    }

    private inner class Harness {
        val store = InMemoryRosenWatchStore()
        val daemon = FakeDaemonRpc()
        val wallet = FakeWalletRpc()
        val log = RecordingEventLog()
        var lastRequest: PaymentRequest? = null
        val indexer = indexer()
        val signer = p2pgate.rosen.offchain.RosenPaymentSigner { request ->
            lastRequest = request
            OperatorResult.Accepted(PaymentStamp("04".repeat(32), poolId.toHex(), request.dealId.toHex(), request.reportKind, request.eventDigest.toHex(), request.reportHeight.toString(), 0, "00".repeat(65)))
        }
        val pipeline = RosenMoneroPipeline(indexer, store, daemon, wallet, signer, p2pgate.monero.Network.MAINNET, 10, log)

        fun register(nonce: Long = 0): String {
            val address = MoneroAddressForTests.decode(TestSupport.MAINNET_1)
            val result = pipeline.register(terms(address, ByteArray(32) { 1 }, nonce).encode(), TestSupport.MAINNET_1, 0, 1_900_000_000, null, 1_800_000_000)
            assertIs<RosenMoneroPipeline.RegisterResult.Registered>(result)
            return result.dealId
        }
    }

    private fun terms(address: p2pgate.monero.MoneroAddressInfo, vaultId: ByteArray, nonce: Long = 0): RosenDealTerms {
        val commitment = RosenMonero.addressCommitment(address, RosenMonero.AddressField.SERVICE_DEPOSIT, vaultId, nonce, 1_000_000_000_000)
        return RosenDealTerms(
            vaultId, nonce, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, commitment, ByteArray(32) { 7 },
            1_000_000_000_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100,
            poolId, poolId, 10_000, 2_000_000,
        )
    }

    private fun indexer(): RosenIndexer {
        val manifest = DeploymentManifest(
            ByteArray(32) { 4 }, "pool", "vault", "deal", "dispute", "permit", emptyMap(), "admit", "report",
            operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32), emptyTree = ByteArray(33),
            dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
            vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
            uiRecipientHash = ByteArray(32) { 8 },
        )
        val indexer = RosenIndexer(manifest)
        listOf(0L, 1L).forEach { nonce ->
            val terms = terms(MoneroAddressForTests.decode(TestSupport.MAINNET_1), ByteArray(32) { 1 }, nonce)
            val deal = RosenBox(
                "deal$nonce", "deal", 8_000_000, 100, listOf(RosenToken("dd".repeat(32), 1)),
                mapOf(4 to BytesValue(terms.dealId), 6 to BytesListValue(listOf(ByteArray(32) { 1 }, poolId, poolId, poolId)),
                    7 to LongsValue(listOf(nonce, 10_000, 100, 0, 0, 2_000_000, 0))),
            )
            indexer.deals[deal.id] = TrackedDeal(deal)
        }
        return indexer
    }
}

private object MoneroAddressForTests {
    fun decode(address: String) = p2pgate.monero.MoneroAddress.decodeAddress(address)
}

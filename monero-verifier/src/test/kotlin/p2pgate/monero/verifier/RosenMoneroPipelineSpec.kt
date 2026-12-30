package p2pgate.monero.verifier

import java.math.BigInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
        h.daemon.txs[txid] = DaemonTx(txid, 1990, false, 0uL, listOf(txid))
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
        h.daemon.txs[txid] = DaemonTx(txid, 1990, false, 0uL, listOf(txid))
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
        h.daemon.txs[txid] = DaemonTx(txid, 1995, false, 0uL, listOf(txid))
        h.daemon.headers[1995] = DaemonBlockHeader(1995, "ef".repeat(32))
        val pending = h.pipeline.attest(dealId, txid, proof, 1000, 1000, 1_800_000_000)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Pending(5, 10), pending)
        // Nothing is stored before a payment can be signed, so the txid is not held for this deal yet.
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
        assertEquals(null, h.store.dealForTxid(txid))
    }

    @Test
    fun `txid cannot back a second Rosen deal and reorg cancels pending signature`() = runBlocking {
        val h = Harness()
        val first = h.register()
        h.daemon.txs[txid] = DaemonTx(txid, 1990, false, 0uL, listOf(txid))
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
        wrongAmount.daemon.txs[txid] = DaemonTx(txid, 1990, false, 0uL, listOf(txid))
        wrongAmount.daemon.headers[1990] = DaemonBlockHeader(1990, "ef".repeat(32))
        assertEquals(
            RosenMoneroPipeline.AttestOutcome.Short(999_999_999_999uL, 1_000_000_000_000uL),
            wrongAmount.pipeline.attest(wrongAmountDeal, txid, proof, 1000, 1000, 1_800_000_000),
        )
        // A short payment no longer ends the watch: the full amount can still be proven.
        assertEquals(RosenWatchStatus.WATCHING, wrongAmount.store.find(wrongAmountDeal)?.status)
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

    private val low = "11".repeat(32)
    private val mid = "5c".repeat(32)
    private val high = "aa".repeat(32)
    private val half = 500_000_000_000uL

    @Test
    fun `two and three payments that add up are signed over one set digest`() = runBlocking {
        val two = Harness()
        val dealId = two.register()
        two.pay(low, 400_000_000_000uL, height = 1985)
        two.pay(high, 600_000_000_000uL, height = 1990)
        val outcome = two.attest(dealId, high, low)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(outcome)
        assertEquals(two.setDigest(dealId, low to 1985L, high to 1990L), outcome.stamp.eventDigest)
        assertEquals(low, two.lastRequest?.txid)
        assertEquals(listOf(high), two.lastRequest?.additionalTxids)
        val stored = two.store.find(dealId)
        assertEquals(RosenWatchStatus.SIGNED, stored?.status)
        assertEquals(listOf(low, high), stored?.payments?.map { it.txid })
        assertEquals(dealId, two.store.dealForTxid(high))
        assertTrue(two.pipeline.isCurrent(outcome.stamp))

        // The order of the request does not matter.
        val reversed = Harness()
        assertEquals(dealId, reversed.register())
        reversed.pay(low, 400_000_000_000uL, height = 1985)
        reversed.pay(high, 600_000_000_000uL, height = 1990)
        assertEquals(outcome.stamp.eventDigest, assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(reversed.attest(dealId, low, high)).stamp.eventDigest)

        val three = Harness()
        val threeDeal = three.register()
        listOf(low, mid, high).forEach { three.pay(it, 400_000_000_000uL) }
        val threeOutcome = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(three.attest(threeDeal, mid, high, low))
        assertEquals(three.setDigest(threeDeal, low to 1990L, mid to 1990L, high to 1990L), threeOutcome.stamp.eventDigest)
        three.log.lines.forEach { line -> assertTrue(listOf(low, mid, high, proof).none { line.contains(it) }) }
    }

    @Test
    fun `a short set stores nothing and the complete set is signed afterwards`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half)
        h.pay(high, half)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Short(half, 1_000_000_000_000uL), h.attest(dealId, low))
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
        assertEquals(null, h.store.dealForTxid(low))
        assertEquals(null, h.lastRequest)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
    }

    @Test
    fun `malformed sets are refused and a correct request still passes afterwards`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half)
        h.pay(high, half)
        h.pay(mid, half, keys = listOf(low))
        val locked = "0b".repeat(32)
        h.pay(locked, half, unlockTime = 2_500uL)
        val unproven = "0c".repeat(32)
        h.pay(unproven, half)
        h.wallet.results[unproven] = TxProofResult(good = false, inPool = false, received = half)
        val empty = "0d".repeat(32)
        h.pay(empty, 0uL)

        fun rejected(reason: String) = RosenMoneroPipeline.AttestOutcome.Rejected(reason)
        assertEquals(rejected("bad_payment_count"), h.pipeline.attest(dealId, emptyList(), 1000, 1000, 1_800_000_000))
        assertEquals(rejected("bad_payment_count"), h.attest(dealId, low, high, mid, locked, unproven))
        assertEquals(rejected("duplicate_txid"), h.attest(dealId, low, low))
        assertEquals(rejected("duplicate_txid"), h.attest(dealId, high, high.uppercase()))
        assertEquals(rejected("bad_txid"), h.attest(dealId, low, "not-a-txid"))
        assertEquals(rejected("bad_proof"), h.attest(dealId, low, unproven))
        assertEquals(rejected("no_payment"), h.attest(dealId, low, empty))
        assertEquals(rejected("tx_not_found"), h.attest(dealId, low, "0e".repeat(32)))
        assertEquals(rejected("locked_output"), h.attest(dealId, low, locked))
        assertEquals(rejected("duplicate_output_key"), h.attest(dealId, low, mid))
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
        assertEquals(null, h.lastRequest)

        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
    }

    @Test
    fun `payments and outputs of one deal cannot back another`(): Unit = runBlocking {
        val h = Harness()
        val first = h.register()
        val second = h.register(nonce = 1)
        h.pay(low, half)
        h.pay(high, half)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(first, low, high))

        // The second payment of the first deal's set is held just like its first.
        h.pay(mid, half)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("replay"), h.attest(second, mid, high))
        // Another transaction that pays to an output key the first deal already counted.
        val copy = "0f".repeat(32)
        h.pay(copy, half, keys = listOf(high))
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("output_key_reused"), h.attest(second, mid, copy))
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(second)?.status)
        assertEquals(null, h.store.dealForTxid(mid))

        val fresh = "1f".repeat(32)
        h.pay(fresh, half)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(second, mid, fresh))
    }

    @Test
    fun `every payment of a set needs the confirmations`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half, height = 1980)
        h.pay(high, half, height = 1996)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Pending(4, 10), h.attest(dealId, low, high))
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
        h.daemon.height = 2_006
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
    }

    @Test
    fun `a signed watch signs its own set again and no other`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        listOf(low, mid, high).forEach { h.pay(it, half) }
        val first = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))

        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("already_signed"), h.attest(dealId, low, mid))
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("already_signed"), h.attest(dealId, low, mid, high))
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("already_signed"), h.attest(dealId, mid, high))
        // A part of the signed set is another set too, even though alone it would only be short.
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("already_signed"), h.attest(dealId, low))
        assertEquals(RosenMoneroPipeline.CollectOutcome.Rejected("already_signed"), h.pipeline.collect(dealId, listOf(MoneroPaymentProof(high, proof)), 1_800_000_000))
        assertEquals(first.stamp.eventDigest, h.store.find(dealId)?.eventDigest)
        assertEquals(null, h.store.dealForTxid(mid))

        val again = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, high, low, reportHeight = 1010))
        assertEquals(first.stamp.eventDigest, again.stamp.eventDigest)
        assertEquals(1010L, h.lastRequest?.reportHeight)
    }

    @Test
    fun `a set the signer refuses is released`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        listOf(low, mid, high).forEach { h.pay(it, half) }
        h.signerRefusal = "stale_report_height"
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("stale_report_height"), h.attest(dealId, low, high))
        val released = h.store.find(dealId)
        assertEquals(RosenWatchStatus.WATCHING, released?.status)
        assertEquals(null, released?.eventDigest)
        assertEquals(null, h.store.dealForTxid(low))

        h.signerRefusal = null
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, mid, high))
    }

    @Test
    fun `a reorg of one payment ends the whole watch and a daemon failure does not`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half, height = 1985)
        h.pay(high, half, height = 1990)
        val accepted = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))

        val header = h.daemon.headers.remove(1990)!!
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
        assertTrue(!h.pipeline.isCurrent(accepted.stamp))
        h.daemon.headers[1990] = header
        assertTrue(h.pipeline.isCurrent(accepted.stamp))

        h.daemon.headers[1990] = DaemonBlockHeader(1990, "00".repeat(32))
        assertTrue(!h.pipeline.isCurrent(accepted.stamp))
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.REORGED, h.store.find(dealId)?.status)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("reorged"), h.attest(dealId, low, high))
    }

    @Test
    fun `the same payments at another height are a reorg and are not signed again`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half, height = 1985)
        h.pay(high, half, height = 1988)
        val first = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
        h.pay(high, half, height = 1989)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("reorged"), h.attest(dealId, low, high))
        assertEquals(RosenWatchStatus.REORGED, h.store.find(dealId)?.status)
        assertEquals(first.stamp.eventDigest, h.store.find(dealId)?.eventDigest)
    }

    @Test
    fun `the same payments in another block at the same height are a reorg`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half, height = 1985)
        h.pay(high, half, height = 1990)
        val first = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
        // The digest does not cover block hashes, so only the stored hash can tell these two apart.
        h.daemon.headers[1990] = DaemonBlockHeader(1990, "00".repeat(32))
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("reorged"), h.attest(dealId, low, high))
        val stored = h.store.find(dealId)
        assertEquals(RosenWatchStatus.REORGED, stored?.status)
        assertEquals(first.stamp.eventDigest, stored?.eventDigest)
        assertEquals("ef".repeat(32), stored?.payments?.last()?.inclusionBlockHash)
    }

    @Test
    fun `a payment the block at its height does not list is not evidence yet`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half, height = 1985)
        h.pay(high, half, height = 1990)
        // get_transactions still reports the old height, but the block now at that height is another one.
        h.daemon.blocks[1990] = DaemonBlock(1990, "00".repeat(32), listOf(mid))
        assertEquals(RosenMoneroPipeline.AttestOutcome.Pending(0, 10), h.attest(dealId, low, high))
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
        assertEquals(null, h.store.dealForTxid(high))
        assertEquals(null, h.lastRequest)

        h.daemon.blocks.remove(1990)
        val accepted = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
        assertEquals("ef".repeat(32), h.store.find(dealId)?.payments?.last()?.inclusionBlockHash)
        assertTrue(h.pipeline.isCurrent(accepted.stamp))
    }

    @Test
    fun `a daemon answer with one transaction twice is refused`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half)
        h.pay(high, half)
        h.daemon.txs[high.uppercase()] = DaemonTx(high.uppercase(), 1990, false, 0uL, listOf(mid))
        val twice = object : MoneroDaemonRpc by h.daemon {
            override suspend fun getTransactions(txids: List<String>): List<DaemonTx> = h.daemon.txs.values.toList()
        }
        val pipeline = RosenMoneroPipeline(h.indexer, h.store, twice, h.wallet, h.signer, p2pgate.monero.Network.MAINNET, 10, h.log, AllOutputsPaid)
        assertEquals(
            RosenMoneroPipeline.AttestOutcome.Rejected("tx_details_unavailable"),
            pipeline.attest(dealId, listOf(MoneroPaymentProof(low, proof), MoneroPaymentProof(high, proof)), 1000, 1000, 1_800_000_000),
        )
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
    }

    @Test
    fun `a binding left unsigned is released by the signer's next clear refusal`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        listOf(low, mid, high).forEach { h.pay(it, half) }
        // What a stop between binding and signing leaves behind.
        h.signerFailure = true
        runCatching { h.attest(dealId, low, high) }
        assertEquals(RosenWatchStatus.CONFIRMING, h.store.find(dealId)?.status)
        h.signerFailure = false
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("already_signed"), h.attest(dealId, mid, high))

        h.signerRefusal = "stale_report_height"
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("stale_report_height"), h.attest(dealId, low, high))
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
        h.signerRefusal = null
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, mid, high))
    }

    @Test
    fun `a signed binding survives late binds unbinds and status changes`() {
        val store = InMemoryRosenWatchStore()
        val open = RosenWatchEntry("0a".repeat(32), byteArrayOf(1), "address", 0, 100uL, 1000, 10)
        store.register(open)
        val payments = listOf(RosenWatchPayment(low, proof, 1985, "ef".repeat(32), listOf(low)), RosenWatchPayment(high, proof, 1990, "ef".repeat(32), listOf(high)))
        val confirming = open.copy(
            status = RosenWatchStatus.CONFIRMING, txid = low, proof = proof, inclusionHeight = 1985,
            inclusionBlockHash = "ef".repeat(32), eventDigest = "d1".repeat(32), payments = payments,
        )
        assertEquals(RosenBindResult.Bound, store.bind(confirming))
        assertEquals(RosenBindResult.Bound, store.bind(confirming.copy(status = RosenWatchStatus.SIGNED)))

        // A request that read the watch before it was signed arrives late: same digest, other hashes.
        val late = confirming.copy(payments = payments.map { it.copy(inclusionBlockHash = "00".repeat(32)) })
        assertEquals(RosenBindResult.Bound, store.bind(late))
        store.unbind(late)
        val signed = store.find(open.dealId)
        assertEquals(RosenWatchStatus.SIGNED, signed?.status)
        assertEquals(payments, signed?.payments)
        assertEquals(open.dealId, store.dealForTxid(high))
        assertEquals(RosenBindResult.AlreadyBound, store.bind(confirming.copy(eventDigest = "d2".repeat(32))))

        // A status change decided on an older copy of the watch does not apply.
        assertTrue(!store.transition(open, RosenWatchStatus.EXPIRED))
        assertEquals(RosenWatchStatus.SIGNED, store.find(open.dealId)?.status)
        assertTrue(store.transition(confirming, RosenWatchStatus.REORGED))
        // REORGED is final: it is not released, not bound again and not changed.
        store.unbind(confirming)
        assertTrue(!store.transition(confirming, RosenWatchStatus.EXPIRED))
        assertEquals(RosenBindResult.AlreadyBound, store.bind(confirming))
        val reorged = store.find(open.dealId)
        assertEquals(RosenWatchStatus.REORGED, reorged?.status)
        assertEquals("d1".repeat(32), reorged?.eventDigest)
        assertEquals(open.dealId, store.dealForTxid(low))
    }

    @Test
    fun `requests racing for one deal sign one digest only`() = runBlocking {
        repeat(20) {
            val h = Harness()
            val dealId = h.register()
            listOf(low, mid, high).forEach { h.pay(it, half) }
            val sets = listOf(listOf(low, high), listOf(mid, high), listOf(low, mid))
            val outcomes = (0 until 12).map { i -> async(Dispatchers.Default) { h.attest(dealId, *sets[i % 3].toTypedArray()) } }.awaitAll()
            val signed = outcomes.filterIsInstance<RosenMoneroPipeline.AttestOutcome.Accepted>().map { it.stamp.eventDigest }.toSet()
            assertEquals(1, signed.size)
            assertEquals(signed.single(), h.store.find(dealId)?.eventDigest)
            assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
            outcomes.filter { it !is RosenMoneroPipeline.AttestOutcome.Accepted }.forEach {
                assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("already_signed"), it)
            }
        }
    }

    @Test
    fun `collect records a set without signing`() = runBlocking {
        val h = Harness()
        val dealId = h.register()
        listOf(low, mid, high).forEach { h.pay(it, half) }
        assertEquals(
            RosenMoneroPipeline.CollectOutcome.Short(half, 1_000_000_000_000uL),
            h.pipeline.collect(dealId, listOf(MoneroPaymentProof(low, proof)), 1_800_000_000),
        )
        val collected = assertIs<RosenMoneroPipeline.CollectOutcome.Accepted>(
            h.pipeline.collect(dealId, listOf(MoneroPaymentProof(high, proof), MoneroPaymentProof(low, proof)), 1_800_000_000),
        )
        assertEquals(h.setDigest(dealId, low to 1990L, high to 1990L), collected.eventDigest)
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
        assertEquals(null, h.lastRequest)
        assertEquals(
            RosenMoneroPipeline.CollectOutcome.Rejected("already_signed"),
            h.pipeline.collect(dealId, listOf(MoneroPaymentProof(low, proof), MoneroPaymentProof(mid, proof)), 1_800_000_000),
        )
    }

    @Test
    fun `only the outputs that pay the deal are reserved`(): Unit = runBlocking {
        val h = Harness()
        val victim = h.register()
        val other = h.register(nonce = 1)
        val pays = "a1".repeat(32)
        val change = "a2".repeat(32)
        h.pay(low, half, keys = listOf(pays, change))
        h.pay(high, half)
        h.paid[low] = PaidOutputs(byPayer = true, keys = listOf(pays))

        // Another deal is paid by a transaction that also carries a copy of the victim's change key
        // and of its paying key, in outputs that do not pay that deal. It is signed first.
        val decoy = "0f".repeat(32)
        val own = "a3".repeat(32)
        h.pay(decoy, half + half, keys = listOf(own, change, pays))
        h.paid[decoy] = PaidOutputs(byPayer = true, keys = listOf(own))
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(other, decoy))

        // The victim's set is not touched by it.
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(victim, low, high))
        val stored = h.store.find(victim)!!.payments.first { it.txid == low }
        assertEquals(1, stored.outputKeys?.size)
        assertTrue(stored.outputKeys!!.single().endsWith(":$pays"))
        assertTrue(stored.reservesOutputs)
    }

    @Test
    fun `a proof that pays none of the outputs is refused`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(txid, half + half)
        h.paid[txid] = null
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("bad_proof"), h.attest(dealId, txid))
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)
        assertEquals(null, h.lastRequest)
    }

    @Test
    fun `a proof made by the receiver reserves nothing`(): Unit = runBlocking {
        val h = Harness()
        val first = h.register()
        val second = h.register(nonce = 1)
        val key = "b1".repeat(32)
        val copy = "0f".repeat(32)
        h.pay(copy, half + half, keys = listOf(key))
        h.pay(txid, half + half, keys = listOf(key))

        // Whoever holds the view key can prove a copy of an output. That takes nothing from the payer's deal.
        val receiverProof = "InProofV2-for-tests"
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(
            h.pipeline.attest(first, listOf(MoneroPaymentProof(copy, receiverProof)), 1000, 1000, 1_800_000_000),
        )
        assertEquals(false, h.store.find(first)!!.payments.single().reservesOutputs)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(second, txid))
    }

    @Test
    fun `a receiver's proof cannot use an output the payer reserved`(): Unit = runBlocking {
        val h = Harness()
        val first = h.register()
        val second = h.register(nonce = 1)
        val key = "b1".repeat(32)
        val copy = "0f".repeat(32)
        h.pay(txid, half + half, keys = listOf(key))
        h.pay(copy, half + half, keys = listOf(key))
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(first, txid))
        assertEquals(
            RosenMoneroPipeline.AttestOutcome.Rejected("output_key_reused"),
            h.pipeline.attest(second, listOf(MoneroPaymentProof(copy, "InProofV2-for-tests")), 1000, 1000, 1_800_000_000),
        )
    }

    @Test
    fun `the same one-time key at another address is another output`(): Unit = runBlocking {
        val h = Harness()
        val first = h.register()
        val elsewhere = h.register(nonce = 2)
        val key = "b1".repeat(32)
        val copy = "0f".repeat(32)
        // A deal to an address of the sender's choosing is paid with a copy of the first deal's output key, and signed first.
        h.pay(copy, half + half, keys = listOf(key))
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(elsewhere, copy))
        h.pay(txid, half + half, keys = listOf(key))
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(first, txid))
    }

    @Test
    fun `after its expiry a signed watch gets no new stamp and stays signed`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(txid, half + half)
        val accepted = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, txid))
        h.lastRequest = null

        // The time is the sender's: a late or a made-up one must not take the signed watch away.
        assertEquals(
            RosenMoneroPipeline.AttestOutcome.Rejected("expired"),
            h.pipeline.attest(dealId, listOf(MoneroPaymentProof(txid, proof)), 1001, 1001, 1_900_000_000),
        )
        assertEquals(RosenMoneroPipeline.CollectOutcome.Rejected("expired"), h.pipeline.collect(dealId, txid, proof, Long.MAX_VALUE))
        assertEquals(null, h.lastRequest)
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
        assertEquals(listOf(dealId), h.store.byStatus(RosenWatchStatus.SIGNED).map { it.dealId })
        assertTrue(h.pipeline.isCurrent(accepted.stamp))
        assertTrue(!h.store.transition(h.store.find(dealId)!!, RosenWatchStatus.EXPIRED))
    }

    @Test
    fun `a chain no longer than a payment's height is a reorg`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half, height = 1985)
        h.pay(high, half, height = 1990)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
        // The daemon reports the chain length: at 1991 the block at 1990 is the newest one.
        h.daemon.height = 1991
        h.daemon.targetHeight = 1991
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
        // A daemon that is behind its peers has a short chain without a reorg: nothing is decided.
        h.daemon.height = 1990
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
        h.daemon.targetHeight = 1990
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.REORGED, h.store.find(dealId)?.status)
    }

    @Test
    fun `block hashes compare without regard to letter case`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(txid, half + half)
        val stamp = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, txid)).stamp
        h.daemon.headers[1990] = DaemonBlockHeader(1990, "EF".repeat(32))
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.SIGNED, h.store.find(dealId)?.status)
        assertEquals(true, h.pipeline.isCurrent(stamp))
    }

    @Test
    fun `a bound watch keeps its first binding when the other party proves the same payment`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(txid, half + half)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(
            h.pipeline.attest(dealId, listOf(MoneroPaymentProof(txid, "InProofV2-for-tests")), 1000, 1000, 1_800_000_000),
        )
        // The payer's proof of the same payment is signed again; the stored binding, made on the receiver's word, is not rewritten.
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, txid))
        assertEquals(false, h.store.find(dealId)!!.payments.single().reservesOutputs)
    }

    @Test
    fun `a header the daemon cannot serve does not hide the reorg of another payment`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(low, half, height = 1985)
        h.pay(high, half, height = 1990)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(h.attest(dealId, low, high))
        h.daemon.headers.remove(1985)
        h.daemon.headers[1990] = DaemonBlockHeader(1990, "00".repeat(32))
        h.pipeline.checkReorgs()
        assertEquals(RosenWatchStatus.REORGED, h.store.find(dealId)?.status)
    }

    @Test
    fun `a daemon behind the payment reports no negative confirmations`(): Unit = runBlocking {
        val h = Harness()
        val dealId = h.register()
        h.pay(txid, half + half, height = 1990)
        h.daemon.height = 1980
        assertEquals(RosenMoneroPipeline.AttestOutcome.Pending(0, 10), h.attest(dealId, txid))
    }

    @Test
    fun `a real testnet payment is read by the finder the pipeline uses by default`(): Unit = runBlocking {
        // The first case of tx-proof-vectors.txt: a payer's proof of 0.2 XMR, made by monero-wallet-rpc on
        // testnet for the deal built below. Its message names that deal, so the proof holds for no other.
        val fields = checkNotNull(javaClass.getResource("/tx-proof-vectors.txt")).readText().lines()
            .first { it.startsWith("testnet a0b1dc00|") }.split("|")
        val realTxid = fields[1]
        val realProof = fields[4]
        val keys = fields[6].split(",")
        val tags = fields[7].split(",").map { it.toInt(16) }
        val address = p2pgate.monero.MoneroAddressInfo(p2pgate.monero.Network.TESTNET, p2pgate.monero.AddressKind.STANDARD, hexToBytes(fields[2]))
        val addressText = p2pgate.monero.MoneroAddress.encodeAddress(address)
        val amount = 200_000_000_000L
        val vault = ByteArray(32) { 0x22 }
        val pool = ByteArray(32) { 0x11 }
        val deposit = RosenMonero.addressCommitment(address, RosenMonero.AddressField.SERVICE_DEPOSIT, vault, 11, amount)
        val receiving = RosenMonero.addressCommitment(address, RosenMonero.AddressField.RECEIVING, vault, 11, amount)
        val terms = RosenDealTerms(
            vault, 11, 1, ByteArray(32) { 1 }, deposit, deposit,
            hexToBytes("1acb28751f541c3a725411b1d1f2bbf4a8a397ce8c4508382e9997a6fca65975"),
            amount, 1, ByteArray(32) { 2 }, receiving, amount, 100, pool, pool, 10_000, 2_000_000,
        )
        assertEquals(fields[3], "ergo-intent/monero-payment/v1:" + terms.dealId.toHex())

        val h = Harness(p2pgate.monero.Network.TESTNET, productionFinder = true)
        h.indexer.deals["real"] = TrackedDeal(
            RosenBox(
                "real", "deal", 8_000_000, 100, listOf(RosenToken("dd".repeat(32), 1)),
                mapOf(4 to BytesValue(terms.dealId), 6 to BytesListValue(listOf(vault, pool, pool, pool)), 7 to LongsValue(listOf(11L, 10_000, 100, 0, 0, 2_000_000, 0))),
            ),
        )
        val registered = assertIs<RosenMoneroPipeline.RegisterResult.Registered>(
            h.pipeline.register(terms.encode(), addressText, 0, 1_900_000_000, null, 1_800_000_000),
        )
        val dealId = registered.dealId
        val extra = hexToBytes(fields[5])
        h.daemon.headers[1990] = DaemonBlockHeader(1990, "ef".repeat(32))
        h.wallet.results[realTxid] = TxProofResult(good = true, inPool = false, received = amount.toULong())
        suspend fun attest() = h.pipeline.attest(dealId, listOf(MoneroPaymentProof(realTxid, realProof)), 1000, 1000, 1_800_000_000)

        // The wallet's word alone is not enough: with the outputs of another transaction the proof pays nothing here.
        h.daemon.txs[realTxid] = DaemonTx(realTxid, 1990, false, 0uL, keys.reversed(), tags.reversed(), extra)
        assertEquals(RosenMoneroPipeline.AttestOutcome.Rejected("bad_proof"), attest())
        assertEquals(RosenWatchStatus.WATCHING, h.store.find(dealId)?.status)

        h.daemon.txs[realTxid] = DaemonTx(realTxid, 1990, false, 0uL, keys, tags, extra)
        assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(attest())
        // Of the two outputs only the second pays the deal address; it is stored under that address and reserved.
        val payment = h.store.find(dealId)!!.payments.single()
        assertEquals(listOf(fields[2].substring(2, 130) + ":" + keys[1]), payment.outputKeys)
        assertEquals(true, payment.reservesOutputs)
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

    private inner class Harness(network: p2pgate.monero.Network = p2pgate.monero.Network.MAINNET, productionFinder: Boolean = false) {
        val store = InMemoryRosenWatchStore()
        val daemon = FakeDaemonRpc()
        val wallet = FakeWalletRpc()
        val log = RecordingEventLog()
        var lastRequest: PaymentRequest? = null
        val indexer = indexer()
        var signerRefusal: String? = null
        var signerFailure = false
        val signer = p2pgate.rosen.offchain.RosenPaymentSigner { request ->
            lastRequest = request
            if (signerFailure) error("signer is down")
            signerRefusal?.let { return@RosenPaymentSigner OperatorResult.Rejected(it) }
            OperatorResult.Accepted(PaymentStamp("04".repeat(32), poolId.toHex(), request.dealId.toHex(), request.reportKind, request.eventDigest.toHex(), request.reportHeight.toString(), 0, "00".repeat(65)))
        }

        /** What a transaction's proof pays, by txid, where a test says so: null for nothing. Otherwise every output, proved by the payer. */
        val paid = mutableMapOf<String, PaidOutputs?>()
        val pipeline = if (productionFinder) {
            // No finder is passed: the pipeline reads the proofs itself, as it does in production.
            RosenMoneroPipeline(indexer, store, daemon, wallet, signer, network, 10, log)
        } else {
            RosenMoneroPipeline(
                indexer, store, daemon, wallet, signer, network, 10, log,
                PaidOutputFinder { tx, address, message, proof -> if (tx.txHash in paid) paid[tx.txHash] else AllOutputsPaid.find(tx, address, message, proof) },
            )
        }

        /** Registers the deal with this nonce; [indexer] gives nonce 2 the second address and the others the first. */
        fun register(nonce: Long = 0): String {
            val text = addressOf(nonce)
            val result = pipeline.register(terms(MoneroAddressForTests.decode(text), ByteArray(32) { 1 }, nonce).encode(), text, 0, 1_900_000_000, null, 1_800_000_000)
            assertIs<RosenMoneroPipeline.RegisterResult.Registered>(result)
            return result.dealId
        }

        /** A mined payment of [amount] to the deal address, with a good proof. */
        fun pay(txid: String, amount: ULong, height: Long = 1990, keys: List<String> = listOf(txid), unlockTime: ULong = 0uL) {
            daemon.txs[txid] = DaemonTx(txid, height, false, unlockTime, keys)
            daemon.headers.getOrPut(height) { DaemonBlockHeader(height, "ef".repeat(32)) }
            wallet.results[txid] = TxProofResult(good = true, inPool = false, received = amount)
        }

        suspend fun attest(dealId: String, vararg txids: String, reportHeight: Long = 1000) =
            pipeline.attest(dealId, txids.map { MoneroPaymentProof(it, proof) }, reportHeight, reportHeight, 1_800_000_000)

        fun setDigest(dealId: String, vararg payments: Pair<String, Long>): String = p2pgate.monero.Event.eventSetId(
            p2pgate.monero.Event.eventSetBytes(
                MoneroAddressForTests.decode(TestSupport.MAINNET_1), hexToBytes(dealId), 1_000_000_000_000uL,
                payments.map { p2pgate.monero.Event.SetPayment(hexToBytes(it.first), it.second.toULong()) },
            ),
        ).toHex()
    }

    private fun addressOf(nonce: Long) = if (nonce == 2L) TestSupport.MAINNET_2 else TestSupport.MAINNET_1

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
        listOf(0L, 1L, 2L).forEach { nonce ->
            val terms = terms(MoneroAddressForTests.decode(addressOf(nonce)), ByteArray(32) { 1 }, nonce)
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

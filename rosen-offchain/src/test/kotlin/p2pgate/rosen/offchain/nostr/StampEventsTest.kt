package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.toHex

class StampEventsTest {
    @Test
    fun `collects five sorted valid pre-deal stamps across duplicate relays`() {
        val keys = List(8) { RosenSchnorr.publicKey(BigInteger.valueOf(it + 1L)) }
        val pool = ByteArray(32) { 2 }
        val vault = ByteArray(32) { 1 }
        val deal = ByteArray(32) { 3 }
        val deployment = ByteArray(32) { 4 }
        val message = RosenProtocol.preDealMessage(pool, deal)
        val events = (0 until 8).map { index ->
            val stamp = PreDealStamp(deployment.toHex(), pool.toHex(), vault.toHex(), "7", deal.toHex(), index, RosenSchnorr.sign(BigInteger.valueOf(index + 1L), message).toHex(), "120")
            StampEvents.preDeal(BigInteger.valueOf(index + 11L), 100, stamp)
        }
        val duplicated = events.shuffled() + events.first()
        val quorum = StampEvents.collectPreDeal(duplicated, deployment, pool, vault, 7, deal, keys, 110)!!
        assertContentEquals(byteArrayOf(0, 1, 2, 3, 4), quorum.indices)
        assertEquals(5, quorum.signatures.size)
        assertNull(StampEvents.collectPreDeal(events.take(4), deployment, pool, vault, 7, deal, keys, 110))
        assertNull(StampEvents.collectPreDeal(events, deployment, pool, vault, 7, deal, keys, 120))
    }

    @Test
    fun `payment quorum rejects a different report height`() {
        val keys = List(8) { RosenSchnorr.publicKey(BigInteger.valueOf(it + 1L)) }
        val pool = ByteArray(32) { 2 }
        val deal = ByteArray(32) { 3 }
        val digest = ByteArray(32) { 9 }
        val deployment = ByteArray(32) { 4 }
        val message = RosenProtocol.paymentMessage(pool, deal, 0, digest, 1000)
        val events = (0 until 5).map { index ->
            val stamp = PaymentStamp(deployment.toHex(), pool.toHex(), deal.toHex(), 0, digest.toHex(), "1000", index, RosenSchnorr.sign(BigInteger.valueOf(index + 1L), message).toHex())
            StampEvents.payment(BigInteger.valueOf(index + 11L), 100, stamp)
        }
        val quorum = StampEvents.collectPayment(events, deployment, pool, deal, 0, digest, 1000, keys)!!
        assertContentEquals(byteArrayOf(0, 1, 2, 3, 4), quorum.indices)
        assertNull(StampEvents.collectPayment(events, deployment, pool, deal, 0, digest, 1001, keys))
    }
}

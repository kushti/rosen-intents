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
    fun `dissolve quorum binds the exact tracker and rejects invalid stamps`() {
        val keys = List(8) { RosenSchnorr.publicKey(BigInteger.valueOf(it + 1L)) }
        val pool = ByteArray(32) { 2 }
        val tracker = ByteArray(32) { 7 }
        val deployment = ByteArray(32) { 4 }
        val message = RosenProtocol.dissolveMessage(pool, tracker)
        val events = (0 until 8).map { index ->
            val stamp = DissolveStamp(
                deployment.toHex(), pool.toHex(), tracker.toHex(), index,
                RosenSchnorr.sign(BigInteger.valueOf(index + 1L), message).toHex(),
            )
            StampEvents.dissolve(BigInteger.valueOf(index + 11L), 100, stamp)
        }

        val quorum = StampEvents.collectDissolve(events.shuffled() + events.first(), deployment, pool, tracker, keys)!!
        assertContentEquals(byteArrayOf(0, 1, 2, 3, 4), quorum.indices)
        assertEquals(5, quorum.signatures.size)
        assertNull(StampEvents.collectDissolve(events.take(4), deployment, pool, tracker, keys))
        assertNull(StampEvents.collectDissolve(events, deployment, pool, ByteArray(32) { 8 }, keys))

        val invalid = DissolveStamp(
            deployment.toHex(), pool.toHex(), tracker.toHex(), 0,
            RosenSchnorr.sign(BigInteger.ONE, RosenProtocol.dissolveMessage(pool, ByteArray(32) { 8 })).toHex(),
        )
        val mutated = listOf(StampEvents.dissolve(BigInteger.valueOf(11), 100, invalid)) + events.drop(1)
        assertNull(StampEvents.collectDissolve(mutated.take(5), deployment, pool, tracker, keys))
    }

    @Test
    fun `payment quorum applies evidence currency and rejects malformed operator indices`() {
        val keys = List(8) { RosenSchnorr.publicKey(BigInteger.valueOf(it + 1L)) }
        val pool = ByteArray(32) { 2 }
        val deal = ByteArray(32) { 3 }
        val deployment = ByteArray(32) { 4 }
        val digest = ByteArray(32) { 9 }
        val message = RosenProtocol.paymentMessage(pool, deal, 1, digest, 1000)
        val events = (0 until 8).map { index ->
            val stamp = PaymentStamp(
                deployment.toHex(), pool.toHex(), deal.toHex(), 1, digest.toHex(), "1000", index,
                RosenSchnorr.sign(BigInteger.valueOf(index + 1L), message).toHex(),
            )
            StampEvents.payment(BigInteger.valueOf(index + 11L), 100, stamp)
        }

        val quorum = StampEvents.collectPayment(events.shuffled(), deployment, pool, deal, 1, digest, 1000, keys)!!
        assertContentEquals(byteArrayOf(0, 1, 2, 3, 4), quorum.indices)
        val withoutFirst = StampEvents.collectPayment(events, deployment, pool, deal, 1, digest, 1000, keys) { it.operatorIndex != 0 }!!
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), withoutFirst.indices)

        val malformed = PaymentStamp(
            deployment.toHex(), pool.toHex(), deal.toHex(), 1, digest.toHex(), "1000", 8,
            RosenSchnorr.sign(BigInteger.ONE, message).toHex(),
        )
        val mutated = listOf(StampEvents.payment(BigInteger.valueOf(11), 100, malformed)) + events.drop(1)
        assertNull(StampEvents.collectPayment(mutated.take(5), deployment, pool, deal, 1, digest, 1000, keys))
    }
}

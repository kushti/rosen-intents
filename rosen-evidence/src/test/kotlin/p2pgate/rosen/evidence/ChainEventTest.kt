package p2pgate.rosen.evidence

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.toHex

class ChainEventTest {
    @Test
    fun `event envelope is deterministic and binds chain asset and locator`() {
        val recipient = ByteArray(32) { 1 }
        val asset = ByteArray(32) { 2 }
        val deal = ByteArray(32) { 3 }
        val locator = EventLocator("ab".repeat(32), 2)
        val encoded = ChainEvent.eventBytes("bitcoin", 3, "mainnet", recipient, asset, deal, 100_000uL, locator, 100uL)
        val again = ChainEvent.eventBytes("bitcoin", 3, "mainnet", recipient, asset, deal, 100_000uL, locator, 100uL)
        assertTrue(encoded.contentEquals(again))
        assertTrue(encoded.size > 100)
        assertEquals("ab".repeat(32), encoded.copyOfRange(encoded.size - 48, encoded.size - 16).toHex())
        assertEquals(ChainEvent.eventId(encoded).toHex(), ChainEvent.eventId(again).toHex())
        val different = ChainEvent.eventBytes("bitcoin", 3, "mainnet", recipient, asset, deal, 100_000uL, locator.copy(eventIndex = 1), 100uL)
        assertTrue(!ChainEvent.eventId(encoded).contentEquals(ChainEvent.eventId(different)))
    }
}

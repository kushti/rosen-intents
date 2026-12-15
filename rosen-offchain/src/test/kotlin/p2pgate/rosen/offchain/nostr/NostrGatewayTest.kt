package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest

class NostrGatewayTest {
    @Test
    fun `gateway publishes to all relays and deduplicates delivery`() = runTest {
        val first = FakeRelay("wss://one")
        val second = FakeRelay("wss://two")
        var handled = 0
        val gateway = NostrGateway(listOf(first, second)) { _, _ -> handled++ }
        val event = NostrEvent.sign(BigInteger.ONE, 100, 7100, emptyList(), "stamp")
        val results = gateway.publish(event)
        assertEquals(setOf("wss://one", "wss://two"), results.keys)
        assertEquals(listOf(event), first.published)
        assertEquals(listOf(event), second.published)
        gateway.accept("wss://one", event)
        gateway.accept("wss://two", event)
        assertEquals(1, handled)
        assertFailsWith<IllegalArgumentException> { gateway.accept("wss://one", event.copy(content = "bad")) }
    }

    private class FakeRelay(override val url: String) : RelayTransport {
        val published = mutableListOf<NostrEvent>()
        override suspend fun publish(event: NostrEvent) { published += event }
        override fun subscribe(kinds: Set<Int>): Flow<NostrEvent> = emptyFlow()
    }
}

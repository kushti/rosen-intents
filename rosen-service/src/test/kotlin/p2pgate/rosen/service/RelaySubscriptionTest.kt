package p2pgate.rosen.service

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import p2pgate.rosen.offchain.nostr.Bip340
import p2pgate.rosen.offchain.nostr.NostrEvent
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PrivateNostrMessenger
import p2pgate.rosen.offchain.nostr.RelayTransport
import p2pgate.rosen.offchain.RosenEventKinds
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.operator.InMemoryOperatorStore
import p2pgate.rosen.operator.OperatorNostrWorker
import p2pgate.rosen.operator.OperatorRole
import p2pgate.rosen.operator.OperatorRuntimeState

class RelaySubscriptionTest {
    private val sender = BigInteger.valueOf(77)

    @Test
    fun `an operator keeps listening after messages for others and broken messages`() = runTest {
        val (mine, other) = BigInteger.valueOf(5_000) to BigInteger.valueOf(5_001)
        fun wrapped(to: BigInteger, text: String) =
            NostrEvent.sign(sender, 100, RosenEventKinds.GIFT_WRAP, listOf(listOf("p", Bip340.publicKey(to).toHex())), text)
        val messages = listOf(wrapped(other, "for someone else"), wrapped(mine, "broken"), wrapped(other, "for someone else again"))
        val store = InMemoryOperatorStore()
        lateinit var operator: OperatorNostrWorker
        val gateway = NostrGateway(emptyList()) { _, event -> operator.onEvent(event) }
        operator = OperatorNostrWorker(
            listOf(Inbox(messages)), gateway, PrivateNostrMessenger(gateway, mine), mine, store,
            OperatorRuntimeState(serviceTestManifest().deploymentId.toHex(), serviceSourcePool, 0, setOf(OperatorRole.SOURCE), false, 0),
            serviceTestIndexer(), null, null,
        )
        coroutineScope { operator.start(this) }
        assertEquals(listOf("not_addressed", null, "not_addressed"), messages.map { store.nostrOutcome(it.id) })
    }

    @Test
    fun `one message that cannot be handled does not end a subscription`() = runTest {
        val handled = mutableListOf<String>()
        val gateway = NostrGateway(emptyList()) { _, event -> handled += event.content; if (event.content == "broken") error("cannot be read") }
        listOf("first", "broken", "last").forEach { gateway.acceptOrSkip("wss://one", NostrEvent.sign(sender, 100, RosenEventKinds.PAYMENT_STAMP, emptyList(), it)) }
        assertEquals(listOf("first", "broken", "last"), handled)
    }

    private class Inbox(private val messages: List<NostrEvent>) : RelayTransport {
        override val url = "wss://one"
        override suspend fun publish(event: NostrEvent) {}
        override fun subscribe(kinds: Set<Int>) = messages.asFlow()
    }
}

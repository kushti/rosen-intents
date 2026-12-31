package p2pgate.rosen.service

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.MessageTypes
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenStateCodec
import p2pgate.rosen.offchain.nostr.PreDealStamp
import p2pgate.rosen.offchain.nostr.RosenCatalog

class PostgresServiceStoreTest {
    @Test
    fun `state and exact action survive restart`() {
        val postgres = EmbeddedPostgres.builder().start()
        val jdbc = postgres.getJdbcUrl("postgres", "postgres")
        try {
            val deal = DealRecord(
                "05".repeat(32), "06".repeat(32), "07".repeat(32), "bot", "0102", "03".repeat(65),
                SERVICE_TEST_MONERO_ADDRESS, SERVICE_TEST_MONERO_ADDRESS, SERVICE_TEST_MONERO_ADDRESS,
                "08".repeat(32), "09".repeat(65), 100, 1000,
            )
            val secondDeal = deal.copy(dealId = "21".repeat(32))
            val quote = QuoteRecord(serviceQuoteRequest(), QuoteOption(
                "06".repeat(32), serviceVault, 1, "aa".repeat(32), "1000", 4, "bb".repeat(32), "950",
                serviceSourcePool, serviceDestinationPool, "100000", "2000000", "1000",
            ), "07".repeat(32), "bot")
            val response = ProtocolEnvelope.create(
                "04".repeat(32), "07".repeat(32), "10".repeat(32), MessageTypes.QUOTE,
                kotlinx.serialization.json.JsonObject(emptyMap()), "service", 100, 1000,
            )
            val input = RosenBox("ab".repeat(32), "funding", 3_000_000, 99, emptyList(), emptyMap(), "bc".repeat(32), 3)
            val transaction = ChainTransaction("action-tx", 100, listOf(input), emptyList(), emptyList())
            val action = ServiceActionRecord(
                "11".repeat(32), deal.dealId, ServiceActionType.COMMIT, state = ServiceOutboxState.PREPARED,
                transaction = transaction, requestHash = "12".repeat(32), stateVersion = 100, createdAt = 100, updatedAt = 100,
            )
            val catalog = RosenCatalog(
                "04".repeat(32), serviceSourcePool, "13".repeat(32), "14".repeat(65), "1000",
                listOf("wss://one", "wss://two"), operatorIndex = 0,
            )
            PostgresServiceStore(jdbc).use { store ->
                store.putQuote(quote)
                assertEquals(NonceReservation.RESERVED, store.putDealWithNonce(deal, serviceVault, 1))
                assertEquals(NonceReservation.ALREADY_RESERVED, store.putDealWithNonce(deal, serviceVault, 1))
                assertEquals(NonceReservation.CONFLICT, store.putDealWithNonce(deal.copy(dealId = "15".repeat(32)), serviceVault, 1))
                assertEquals(NonceReservation.RESERVED, store.putDealWithNonce(secondDeal, serviceSecondVault, 1))
                assertEquals(NonceReservation.ALREADY_RESERVED, store.putDealWithNonce(secondDeal, serviceSecondVault, 1))
                assertEquals(deal.dealId, store.nonceDeal(serviceVault, 1))
                assertEquals(secondDeal.dealId, store.nonceDeal(serviceSecondVault, 1))
                store.recordRequest(StoredRequest("write", "bot", "16".repeat(32), "quotes", "17".repeat(32), response))
                store.upsertOperatorCatalog(OperatorCatalogRecord(serviceSourcePool, 0, catalog))
                store.recordPreDealStamp(PreDealStampRecord("18".repeat(32), PreDealStamp(
                    "04".repeat(32), serviceSourcePool, serviceVault, "1", deal.dealId, 0, "19".repeat(65), "1000",
                )))
                store.insertAction(action)
                store.updateAction(action.copy(state = ServiceOutboxState.FAILED, signedJson = "signed", broadcastId = "20".repeat(32)))
                assertTrue(store.conflictingActiveInputs(setOf(input.id)).contains(input.id))
                store.recordBlock(ChainBlock("block-100", "block-99", 100, listOf(transaction)), serviceTestIndexer().snapshot())
            }
            PostgresServiceStore(jdbc).use { restored ->
                assertEquals(deal, restored.deal(deal.dealId))
                assertEquals(secondDeal, restored.deal(secondDeal.dealId))
                assertEquals(deal.dealId, restored.nonceDeal(serviceVault, 1))
                assertEquals(secondDeal.dealId, restored.nonceDeal(serviceSecondVault, 1))
                assertEquals(quote, restored.quote(quote.option.quoteId))
                assertEquals(response, restored.request("write", "bot", "16".repeat(32))?.response)
                assertEquals(1000, restored.operatorCatalog(serviceSourcePool, 0, 100)?.catalog?.expiresAt?.toLong())
                assertEquals(1, restored.preDealStamps(deal.dealId).size)
                val restoredAction = assertNotNull(restored.action(action.id))
                assertEquals(3, restoredAction.transaction.inputs.single().outputIndex)
                assertEquals("signed", restoredAction.signedJson)
                assertEquals("20".repeat(32), restoredAction.broadcastId)
                assertEquals(RosenStateCodec.encodeTransaction(transaction), RosenStateCodec.encodeTransaction(restoredAction.transaction))
                assertEquals(100, restored.latestSnapshot()?.lastHeight)
                restored.updateAction(restoredAction.copy(state = ServiceOutboxState.REORGED))
                assertTrue(restored.conflictingActiveInputs(setOf(input.id)).isEmpty())
            }
        } finally {
            postgres.close()
        }
    }

    @Test
    fun `rollback reopens confirmed actions whose transactions it removes`() {
        checkRollbackReopensActions(InMemoryServiceStore()) { it }
        val postgres = EmbeddedPostgres.builder().start()
        val jdbc = postgres.getJdbcUrl("postgres", "postgres")
        try {
            checkRollbackReopensActions(PostgresServiceStore(jdbc)) { store ->
                store.close()
                PostgresServiceStore(jdbc)
            }
        } finally {
            postgres.close()
        }
    }

    private fun checkRollbackReopensActions(initial: ServiceStore, reopen: (ServiceStore) -> ServiceStore) {
        fun box(byte: String) = RosenBox(byte.repeat(32), "funding", 3_000_000, 99, emptyList(), emptyMap(), "bc".repeat(32), 0)
        fun action(byte: String, state: ServiceOutboxState, vararg inputs: RosenBox) = ServiceActionRecord(
            byte.repeat(32), "05".repeat(32), ServiceActionType.SERVICE_MERGE, state = ServiceOutboxState.PREPARED,
            transaction = ChainTransaction("model-$byte", 100, inputs.toList(), emptyList(), emptyList()),
            requestHash = "12".repeat(32), stateVersion = 100, createdAt = 100, updatedAt = 100,
        ).also {
            initial.insertAction(it)
            initial.updateAction(it.copy(state = state, signedJson = "signed-$byte", broadcastId = "tx-$byte"))
        }
        fun block(height: Int, vararg ids: String) = initial.recordBlock(
            ChainBlock("block-$height", "block-${height - 1}", height, ids.map { ChainTransaction(it, height, emptyList(), emptyList(), emptyList()) }), null,
        )
        val kept = action("a1", ServiceOutboxState.CONFIRMED, box("b1"))
        val dropped = action("a2", ServiceOutboxState.CONFIRMED, box("b2"))
        val replaced = action("a3", ServiceOutboxState.CONFIRMED, box("b3"), box("b4"))
        val replacement = action("a4", ServiceOutboxState.BROADCAST, box("b3"), box("b5"))
        block(101, "tx-a1")
        block(102, "tx-a2", "other")
        block(103, "tx-a3")

        initial.rollbackTo(101, serviceTestIndexer(101).snapshot())

        val store = reopen(initial)
        try {
            assertEquals(101, store.cursorHeight())
            assertEquals(ServiceOutboxState.CONFIRMED, store.action(kept.id)?.state)
            val reopened = assertNotNull(store.action(dropped.id))
            assertEquals(ServiceOutboxState.BROADCAST, reopened.state)
            assertEquals("signed-a2", reopened.signedJson)
            assertEquals(ServiceOutboxState.REORGED, store.action(replaced.id)?.state)
            assertEquals(ServiceOutboxState.BROADCAST, store.action(replacement.id)?.state)
            assertEquals(
                setOf(box("b2").id, box("b3").id, box("b5").id),
                store.conflictingActiveInputs((1..5).map { box("b$it").id }.toSet()),
            )
        } finally {
            store.close()
        }
    }
}

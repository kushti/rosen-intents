package p2pgate.rosen.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenRuntimeContracts
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.operator.liveManifest
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import sigmastate.crypto.DLogProtocol

class ServiceTransactionRecoveryTest {
    @Test
    fun `retry submits exact signed json and reorg requires original input availability`() = runTest {
        val store = InMemoryServiceStore()
        val indexer = serviceTestIndexer()
        val id = "ab".repeat(32)
        val signedJson = """{"id":"$id","inputs":[],"outputs":[]}"""
        val input = RosenBox("cd".repeat(32), "funding", 1_000_000, 99, emptyList(), emptyMap())
        val action = ServiceActionRecord(
            "11".repeat(32), "12".repeat(32), ServiceActionType.COMMIT, state = ServiceOutboxState.FAILED,
            transaction = ChainTransaction("model", 100, listOf(input), emptyList(), emptyList()), requestHash = "13".repeat(32),
            stateVersion = 99, signedJson = signedJson, broadcastId = id, createdAt = 100, updatedAt = 100,
        )
        store.insertAction(action)
        var submissions = 0
        var submitted = ""
        var originalInputAvailable = false
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/transactions" -> {
                    submissions++
                    submitted = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    respond("\"$id\"", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
                }
                path == "/utxo/withPool/byId/${input.id}" && originalInputAvailable -> respond("{}")
                else -> respond("missing", HttpStatusCode.NotFound)
            }
        })
        val node = p2pgate.rosen.offchain.RosenErgoNode("http://node", client)
        try {
            val fundingTree = SigmaBridge.p2pkTree(DLogProtocol.DLogProverInput(serviceOwner).publicImage())
            val fundingAddress = Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(serviceOwner).publicImage(), NetworkType.MAINNET).toString()
            val manifest = liveManifest(
                "00173ff7092f265c17d4a6dc373e501f9f167666b16fb342c2c7ec5da76a5c45",
                "42d54a518c1e8f1aa8618971578224b5c6378a19dd4491fcad76afa9ec45ba4b",
                "9d526aaf6aec905684079cb00c6868d50e5aec8631d664d5b067b57c9d15030c",
                "ee".repeat(32), fundingAddress, listOf(
                    "a727e720fce7d52dd6429db7d727de090a4bb0c3f0857c7c03c33416d5694df6",
                    "0d4b5d8392f3626b88c1e25020b7776abe45a0178b5b704ae5ab3b49a44784d2",
                    "4c4283962aa26ea330b6bac09b6b26ccbfa12a0c8948220719b56a4d7158a099",
                    "357ee9bf0a67266524c3c353af56022003e5a725a99dbbddab8cc612262d5e07",
                    "9fc987615a0deab32d0a2250c62c93dc6dd4fb02dfee5f8524aa52cfd3a54b03",
                    "019a15e137f59cd3014b5442bd1a332393d408493e95f82addd36a0f2af5a776",
                    "1a".repeat(32),
                ),
            )
            val contracts = RosenRuntimeContracts(manifest, "mainnet")
            val executor = AppkitServiceTransactionExecutor(store, contracts, "mainnet", fundingTree, node, serviceOwner, indexer)
            val retried = executor.reconcile(action)
            assertEquals(ServiceOutboxState.BROADCAST, retried.state, retried.error)
            assertEquals(signedJson, submitted)
            assertEquals(1, submissions)

            originalInputAvailable = true
            val reorged = executor.reconcile(retried)
            assertEquals(ServiceOutboxState.REORGED, reorged.state)
            assertEquals(1, submissions)
            assertTrue(reorged.error == "not_on_canonical_chain")
        } finally {
            node.close()
        }
    }
}

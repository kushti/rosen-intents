package p2pgate.rosen.service

import java.math.BigInteger
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*

internal const val SERVICE_TEST_MONERO_ADDRESS = "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm"
internal val serviceSourcePool = "01".repeat(32)
internal val serviceDestinationPool = "02".repeat(32)
internal val serviceVault = "03".repeat(32)
internal val serviceOwner = BigInteger.valueOf(2000L)

internal fun serviceTestManifest(): DeploymentManifest {
    val poolTree = SigmaBridge.avlEmptyInsertOnly(40, 32).tree()
    val vaultTree = SigmaBridge.avlEmptyInsertOnly().tree()
    val actions = listOf("admit", "report", "open", "merge", "refund", "payout", "dissolve")
    return DeploymentManifest(
        deploymentId = ByteArray(32) { 4 },
        poolScriptHash = "pool", vaultScriptHash = "vault", dealScriptHash = "deal", disputeScriptHash = "dispute", permitScriptHash = "permit",
        actionScripts = actions.associate { it to it },
        admitOperatorActionNft = "admit", sourceReportActionNft = "report", openDisputeActionNft = "open",
        serviceMergeActionNft = "merge", noDealMergeActionNft = "refund", userPayoutActionNft = "payout", dissolveActionNft = "dissolve",
        operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32),
        emptyTree = SigmaBridge.avlDigest(poolTree), vaultEmptyTree = SigmaBridge.avlDigest(vaultTree),
        dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
        vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
        uiRecipientHash = ByteArray(32) { 8 }, minimumPayoutAmount = 10_000,
    )
}

internal fun serviceTestIndexer(height: Int = 100): RosenIndexer {
    val manifest = serviceTestManifest()
    val indexer = RosenIndexer(manifest)
    listOf(serviceSourcePool, serviceDestinationPool).forEachIndexed { poolIndex, poolId ->
        val operatorToken = "1${poolIndex + 1}".padStart(64, '0')
        val disputeToken = "2${poolIndex + 1}".padStart(64, '0')
        val box = RosenBox(
            "$poolId:0", "pool", 1_000_000, 1,
            listOf(RosenToken(poolId, 1), RosenToken(disputeToken, 100), RosenToken(operatorToken, 0)),
            mapOf(
                4 to BytesListValue(List(8) { index -> RosenSchnorr.publicKey(BigInteger.valueOf(1001L + index)) }),
                5 to TreeValue(manifest.emptyTree),
                6 to LongsValue(listOf(8, 5, 180, 50_000, 500_000_000)),
                7 to BytesValue(ByteArray(32) { 7 }), 8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
                9 to BytesListValue(listOf(operatorToken.hexToBytes(), disputeToken.hexToBytes())),
            ),
        )
        indexer.pools[poolId] = TrackedPool(box)
    }
    val collateral = "aa".repeat(32)
    val dealToken = "cc".repeat(32)
    val vault = RosenBox(
        "$serviceVault:0", "vault", 100_000_000, 1,
        listOf(RosenToken(serviceVault, 1), RosenToken(collateral, 100_000_000_000), RosenToken(dealToken, 100)),
        mapOf(
            4 to GroupValue(RosenSchnorr.publicKey(serviceOwner)), 5 to TreeValue(manifest.vaultEmptyTree),
            6 to LongValue(0), 7 to LongValue(0), 8 to LongsValue(listOf(0, 0)), 9 to BytesValue(serviceSourcePool.hexToBytes()),
        ),
    )
    indexer.vaults[serviceVault] = TrackedVault(vault)
    indexer.apply(ChainTransaction("init", height, emptyList(), emptyList(), emptyList()))
    return indexer
}

internal fun serviceQuotePolicy() = StaticQuotePolicy(listOf(QuotePairPolicy(
    1, "aa".repeat(32), 4, "bb".repeat(32), 95, 100, 100_000, 1_000, 1_000_000_000_000,
)))

internal fun serviceAddressProvider() = DefaultAddressProvider(
    mapOf(1 to "monero", 4 to "ergo"), p2pgate.monero.Network.MAINNET,
    configuredDeposits = mapOf(1 to SERVICE_TEST_MONERO_ADDRESS),
)

internal fun serviceQuoteRequest(): QuoteRequestBody {
    val tree = SigmaBridge.p2pkTree(sigmastate.crypto.DLogProtocol.DLogProverInput(serviceOwner).publicImage())
    return QuoteRequestBody(
        1, "aa".repeat(32), SERVICE_TEST_MONERO_ADDRESS, "1000000",
        4, "bb".repeat(32), org.ergoplatform.appkit.Address.fromSigmaBoolean(
            sigmastate.crypto.DLogProtocol.DLogProverInput(serviceOwner).publicImage(), org.ergoplatform.appkit.NetworkType.MAINNET,
        ).toString(), SigmaBridge.blake2b256(tree.bytes()).toHex(), tree.bytes().toHex(),
    )
}

internal val serviceSecondVault = "05".repeat(32)

internal fun serviceAddVault(indexer: RosenIndexer, vaultId: String = serviceSecondVault) {
    val base = indexer.vaults.getValue(serviceVault).box
    indexer.vaults[vaultId] = TrackedVault(base.copy(
        id = "$vaultId:0",
        tokens = listOf(base.tokens[0].copy(id = vaultId), base.tokens[1], base.tokens[2]),
    ))
}

internal class FakeServiceOrchestrator : ServiceOrchestrator {
    var commits = 0
    override suspend fun startCommit(deal: DealRecord): ServiceActionRecord? { commits++; return null }
    override suspend fun submitProof(deal: DealRecord, request: PaymentProofBody) = ProofResponseBody(deal.dealId, request.reportKind, "COLLECTING", 0)
    override suspend fun requestAction(deal: DealRecord, request: DealActionBody): ServiceActionRecord = error("not implemented")
    override fun nextActions(deal: DealRecord): List<String> = emptyList()
}

internal fun serviceApplication(
    store: InMemoryServiceStore = InMemoryServiceStore(),
    indexer: RosenIndexer = serviceTestIndexer(),
    orchestrator: ServiceOrchestrator = FakeServiceOrchestrator(),
    vaultIds: List<String> = listOf(serviceVault),
    addressProvider: AddressProvider = serviceAddressProvider(),
    quotePolicy: StaticQuotePolicy = serviceQuotePolicy(),
): RosenServiceApplication = RosenServiceApplication(
    serviceTestManifest(), "mainnet", vaultIds, serviceSourcePool, serviceDestinationPool,
    serviceOwner, BigInteger.valueOf(3000), listOf("wss://relay-one", "wss://relay-two"), store, indexer,
    quotePolicy, addressProvider, orchestrator, ServiceRuntimeState(2).apply {
        chainHeight = 100
        nodeHeight = 100
        relaysUp = 2
    },
    clockSeconds = { 100 },
)

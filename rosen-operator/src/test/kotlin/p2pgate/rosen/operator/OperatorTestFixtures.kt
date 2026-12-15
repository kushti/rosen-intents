package p2pgate.rosen.operator

import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*

internal fun operatorTestManifest(): DeploymentManifest {
    val tree = SigmaBridge.avlEmptyInsertOnly(40, 32).tree()
    return DeploymentManifest(
        deploymentId = ByteArray(32) { 4 },
        poolScriptHash = "pool", vaultScriptHash = "vault", dealScriptHash = "deal",
        disputeScriptHash = "dispute", permitScriptHash = "permit", actionScripts = emptyMap(),
        admitOperatorActionNft = "admit", topUpActionNft = "topup", sourceReportActionNft = "report",
        operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32),
        emptyTree = SigmaBridge.avlDigest(tree), dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000,
        settlementReserve = 5_000_000, vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000,
        permitMinNanoErg = 1_000_000, uiRecipientHash = ByteArray(32) { 8 },
    )
}

internal fun operatorPoolGenesis(manifest: DeploymentManifest, height: Int = 1): ChainTransaction {
    val funding = RosenBox("funding", "other", 10_000_000, height, emptyList(), emptyMap())
    return RosenDeploymentFactory.poolGenesis(
        manifest, RosenPoolDeployment("01".repeat(32), "02".repeat(32), "03".repeat(32), "04".repeat(32)),
        listOf(funding), "genesis", height,
    )
}

internal fun operatorEmptyTransaction(height: Int, id: String = "tx-$height") = ChainTransaction(
    id, height, listOf(RosenBox("funding-$id", "other", 1_000_000, height, emptyList(), emptyMap())), emptyList(), emptyList(),
)

internal fun operatorBlock(height: Int, id: String, parent: String, transactions: List<ChainTransaction>) =
    ChainBlock(id, parent, height, transactions)

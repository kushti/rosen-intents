package p2pgate.rosen.offchain

internal data class ResolvedDealPools(
    val source: TrackedPool,
    val destination: TrackedPool,
    val attestation: TrackedPool,
)

internal fun RosenIndexer.trackedVaultInput(tx: ChainTransaction): TrackedVault? {
    val input = tx.inputs.firstOrNull { candidate -> vaults.values.any { it.box.id == candidate.id } } ?: return null
    return vaults.values.first { it.box.id == input.id }
}

internal fun RosenIndexer.trackedDealInput(tx: ChainTransaction): RosenBox? =
    tx.inputs.firstOrNull { deals.containsKey(it.id) }

internal fun RosenIndexer.trackedPoolInput(tx: ChainTransaction): TrackedPool? {
    val input = tx.inputs.firstOrNull { candidate -> pools.values.any { it.box.id == candidate.id } } ?: return null
    return pools.values.first { it.box.id == input.id }
}

internal fun RosenIndexer.trackedPoolInputAt(tx: ChainTransaction, inputIndex: Int): TrackedPool? =
    tx.inputs.getOrNull(inputIndex)?.let { candidate -> pools.values.firstOrNull { it.box.id == candidate.id } }

internal fun RosenIndexer.formedPoolDataInput(tx: ChainTransaction, poolId: String): TrackedPool? {
    val input = tx.dataInputs.firstOrNull {
        pools[it.token(0).id]?.formed == true && it.token(0).id == poolId
    } ?: return null
    return pools[input.token(0).id]
}

internal fun RosenIndexer.resolveDealPools(tx: ChainTransaction, deal: RosenBox, disputeForm: Boolean): ResolvedDealPools? {
    val source = formedPoolDataInput(tx, deal.byteLists(6)[1].toHex()) ?: return null
    val destination = (if (disputeForm) {
        trackedPoolInputAt(tx, 3)
    } else if (deal.byteLists(6)[2].contentEquals(deal.byteLists(6)[1])) {
        source
    } else {
        formedPoolDataInput(tx, deal.byteLists(6)[2].toHex())
    }) ?: return null
    val attestationId = deal.byteLists(6)[3].toHex()
    val attestation = when (attestationId) {
        source.box.token(0).id -> source
        destination.box.token(0).id -> destination
        else -> formedPoolDataInput(tx, attestationId)
    } ?: return null
    return ResolvedDealPools(source, destination, attestation)
}

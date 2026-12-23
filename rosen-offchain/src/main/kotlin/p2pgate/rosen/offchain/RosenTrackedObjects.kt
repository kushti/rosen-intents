package p2pgate.rosen.offchain

fun RosenIndexer.trackedDeal(dealId: String): TrackedDeal? =
    deals[dealId] ?: deals.values.firstOrNull { it.box.bytes(4).toHex() == dealId }

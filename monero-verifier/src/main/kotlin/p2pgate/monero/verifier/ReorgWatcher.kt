package p2pgate.monero.verifier

/**
 * Reorg handling (`phase-1-monero-oracle.md` §4.4): polls `get_info` and
 * re-checks every entry in `CONFIRMING` / `READY` / `POSTED`. If the canonical
 * block at `inclusionHeight` no longer carries the payment's block hash, the
 * entry becomes `REORGED`: an unposted attestation is cancelled, and an
 * already-posted one raises an alert (the vault may already have released —
 * that residual risk is why the confirmation depth exists).
 */
class ReorgWatcher(
    private val daemon: MoneroDaemonRpc,
    private val store: WatchStore,
    private val log: EventLog,
) {

    suspend fun checkOnce() {
        val info = daemon.getInfo()
        val watched = store.byStatus(WatchStatus.CONFIRMING, WatchStatus.READY, WatchStatus.POSTED)
        for (entry in watched) {
            val inclusionHeight = entry.inclusionHeight ?: continue
            val reorged = info.height < inclusionHeight ||
                runCatching { daemon.getBlockHeaderByHeight(inclusionHeight).hash }.getOrNull() != entry.inclusionBlockHash
            if (!reorged) continue
            store.update(entry.copy(status = WatchStatus.REORGED))
            if (entry.status == WatchStatus.POSTED) {
                log.warn("REORG of a posted attestation dealId=${entry.dealId} — the vault may already have released")
            } else {
                log.info("reorg cancelled pending attestation dealId=${entry.dealId}")
            }
        }
    }
}

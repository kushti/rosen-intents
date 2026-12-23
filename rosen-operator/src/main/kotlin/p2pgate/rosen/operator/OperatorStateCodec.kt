package p2pgate.rosen.operator

import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenIndexerSnapshot
import p2pgate.rosen.offchain.RosenStateCodec

object OperatorStateCodec {
    fun encodeTransaction(transaction: ChainTransaction): String = RosenStateCodec.encodeTransaction(transaction)
    fun decodeTransaction(encoded: String): ChainTransaction = RosenStateCodec.decodeTransaction(encoded)
    fun encodeSnapshot(snapshot: RosenIndexerSnapshot): String = RosenStateCodec.encodeSnapshot(snapshot)
    fun decodeSnapshot(encoded: String): RosenIndexerSnapshot = RosenStateCodec.decodeSnapshot(encoded)
}

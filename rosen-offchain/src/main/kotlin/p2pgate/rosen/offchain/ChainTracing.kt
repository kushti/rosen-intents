package p2pgate.rosen.offchain

import p2pgate.dealprotocol.Blake2b256

fun recordChainTransaction(sink: TraceSink, transaction: ChainTransaction, deploymentId: ByteArray, actor: String, dealIdBytes: ByteArray?) {
    val id = Blake2b256.digest(transaction.id.encodeToByteArray()).toHex()
    val dealId = dealIdBytes
    val message = TraceMessage(
        messageId = id,
        traceId = dealId?.let { Blake2b256.digest(it).toHex() } ?: id,
        deploymentId = deploymentId.toHex(),
        dealId = dealId?.toHex(),
        requestId = id,
        messageType = "ErgoTransaction",
        sourceActor = actor,
        destinationActor = "ergo-node",
        transport = TraceTransport.ERGO,
        endpoint = "ergo-node",
        protocolObjectId = transaction.id,
        payloadHash = Blake2b256.digest(transaction.id.encodeToByteArray()).toHex(),
        payload = null,
        sentAt = transaction.height.toLong(),
    )
    sink.record(TraceRecord(message, traceObservation(message, TracePhase.SEND, actor, "broadcast", transaction.height.toLong())))
}

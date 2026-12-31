package p2pgate.rosen.service

import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenContextTypes
import p2pgate.rosen.offchain.RosenNodeChainGateway
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.toHex
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import sigma.ast.ErgoTree

object ServiceTransactionSupport {
    const val MIN_CHANGE_NANOERG: Long = 1_000_000L

    val minerFeeTree: ErgoTree = ErgoTree.fromHex("1005040004000e36100204a00b08cd0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798ea02d192a39a8cc7a701730073011001020402d19683030193a38cc7b2a57300000193c2b2a57301007473027303830108cdeeac93b1a57304")
    val minerFeeScriptHash: String = SigmaBridge.blake2b256(minerFeeTree.bytes()).toHex()

    fun withFunding(
        transaction: ChainTransaction,
        funding: RosenBox,
        minerFeeNanoErg: Long,
        minChangeNanoErg: Long = MIN_CHANGE_NANOERG,
    ): ChainTransaction {
        require(minerFeeNanoErg > 0 && minChangeNanoErg > 0) { "miner fee and minimum change must be positive" }
        require(funding.tokens.isEmpty() && funding.value >= minerFeeNanoErg) { "funding input is insufficient or contains tokens" }
        val change = funding.value - minerFeeNanoErg
        require(change == 0L || change >= minChangeNanoErg) { "funding change $change is below minimum box value $minChangeNanoErg" }
        val inputs = if (transaction.inputs.any { it.id == funding.id }) transaction.inputs else transaction.inputs + funding
        val minerFee = RosenBox("${transaction.id}:fee", minerFeeScriptHash, minerFeeNanoErg, transaction.height, emptyList(), emptyMap(), transaction.id)
        val outputs = transaction.outputs + minerFee + if (change > 0) {
            listOf(RosenBox("${transaction.id}:change", funding.scriptHash, change, transaction.height, emptyList(), emptyMap(), transaction.id))
        } else emptyList()
        return transaction.copy(inputs = inputs, outputs = outputs)
    }

    fun contextTypes(action: ServiceActionRecord): Map<Int, RosenContextTypes> = when (action.type) {
        ServiceActionType.COMMIT -> mapOf(0 to RosenContextTypes(byteVariables = setOf(0, 7)))
        ServiceActionType.SOURCE_REPORT -> mapOf(
            0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
            2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
        )
        ServiceActionType.OPEN_DISPUTE -> mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
            3 to RosenContextTypes(byteVariables = setOf(0)),
        )
        ServiceActionType.FINALIZE_DISPUTE -> mapOf(0 to RosenContextTypes(byteVariables = setOf(0)))
        ServiceActionType.SOURCE_DISPUTE_REPORT -> mapOf(
            0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
            2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)),
            4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        )
        ServiceActionType.SERVICE_MERGE -> mapOf(
            0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
            1 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
            2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)),
            4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        )
        ServiceActionType.NO_DEAL_MERGE -> mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1)),
            1 to RosenContextTypes(byteVariables = setOf(0, 1)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)),
            4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        )
        ServiceActionType.USER_PAYOUT -> mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            1 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)),
            4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        )
    }
}

fun interface ServiceFundingProvider {
    suspend fun fundingBox(minimumNanoErg: Long, excludedBoxIds: Set<String>): RosenBox
}

class NodeServiceFundingProvider(
    private val node: RosenErgoNode,
    private val chain: RosenNodeChainGateway,
    private val address: String,
) : ServiceFundingProvider {
    override suspend fun fundingBox(minimumNanoErg: Long, excludedBoxIds: Set<String>): RosenBox {
        require(minimumNanoErg > 0) { "minimum funding must be positive" }
        val minChange = ServiceTransactionSupport.MIN_CHANGE_NANOERG
        return node.unspentByAddress(address)
            .map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
            .firstOrNull {
                it.id !in excludedBoxIds && it.tokens.isEmpty() && it.value >= minimumNanoErg &&
                    (it.value == minimumNanoErg || it.value - minimumNanoErg >= minChange)
            }
            ?: error("no suitable unused funding box with exact $minimumNanoErg nanoERG or change of at least $minChange nanoERG")
    }
}

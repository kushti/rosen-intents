package p2pgate.monero.verifier

import org.ergoplatform.ErgoBox
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.BlockchainDataSource
import org.ergoplatform.appkit.BlockHeader
import org.ergoplatform.appkit.BlockchainParameters
import org.ergoplatform.appkit.ColdErgoClient
import org.ergoplatform.appkit.InputBox
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.appkit.SignedTransaction
import org.ergoplatform.appkit.Transaction
import org.ergoplatform.appkit.impl.BlockchainContextImpl
import org.ergoplatform.appkit.impl.NodeInfoParameters
import org.ergoplatform.appkit.impl.UnsignedTransactionImpl
import org.ergoplatform.restapi.client.NodeInfo
import org.ergoplatform.restapi.client.Parameters
import org.ergoplatform.sdk.ExtendedInputBox
import org.ergoplatform.sdk.JavaHelpers
import org.ergoplatform.sdk.wallet.protocol.context.BlockchainStateContext
import scala.Tuple2
import sigmastate.crypto.DLogProtocol
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

/**
 * An Ergo box as plain chain data across the [ErgoChain] seam — no appkit/sigma
 * types, so tests construct fakes without the chain stack. [registers] maps
 * register index (4..9) to raw `Coll[Byte]` value bytes (the only register
 * shape the oracle and funding boxes carry).
 */
class ErgoBoxData(
    val boxId: String,
    val transactionId: String,
    val index: Int,
    val value: Long,
    val creationHeight: Int,
    val ergoTreeHex: String,
    val tokens: List<Pair<String, Long>>,
    val registers: Map<Int, ByteArray> = emptyMap(),
) {
    init {
        require(value > 0) { "box value must be positive, got $value" }
    }

    fun toErgoBox(): ErgoBox = SigmaInterop.box(
        value,
        JavaHelpers.decodeStringToErgoTree(ergoTreeHex),
        if (tokens.isEmpty()) SigmaInterop.emptyTokens()
        else SigmaInterop.tokens(tokens.map { Tuple2.apply(hexToBytes(it.first), it.second) }),
        SigmaInterop.byteRegs(registers.map { Tuple2.apply(it.key, it.value) }),
        transactionId, index.toShort(), creationHeight,
    )

    fun registerBytes(r: Int): ByteArray? = registers[r]
}

/**
 * Ergo chain access for the poster (`phase-1-monero-oracle.md` §4.5), behind an
 * interface so every poster test is offline. The explorer/node-backed
 * implementation lives in [ExplorerErgoChain].
 */
interface ErgoChain {
    /** The current unspent box carrying the configured oracle NFT. */
    fun currentOracleBox(): ErgoBoxData

    /** A fee/top-up input spendable by the oracle key, value >= [minValueNanoErg]. Throws when none exists. */
    fun fundingBox(minValueNanoErg: Long): ErgoBoxData

    fun currentHeight(): Int

    /** Broadcasts [tx]; returns the transaction id. Throws on rejection. */
    fun broadcast(tx: SignedTransaction): String
}

/**
 * The attestation poster (§4.5/§5.3): spends the oracle box and recreates it at
 * `OUTPUTS(0)` with the same proposition bytes (config `ORACLE_ERGO_TREE_HEX`),
 * the same NFT (id and amount — the contract enforces this) and `R4 = dealId`.
 * Signed with the oracle key from the keystore; broadcast via node/explorer.
 *
 * The serialization rule (oracle.es's header comment, p2pgate's OracleClient
 * discipline):
 *  - one attestation in flight — a second request while one is unconfirmed
 *    gets [PostResult.InFlight] (the API turns it into `409 in_flight`);
 *  - the deal id and the current box are re-checked against the chain before
 *    signing (an on-chain `R4 == dealId` means already posted);
 *  - never twice per `dealId` — remembered locally AND re-checked on chain;
 *  - on broadcast failure nothing is marked: the entry stays `READY` and
 *    retryable, and the oracle box is never left ambiguous.
 */
class Poster(
    private val oracleErgoTreeHex: String,
    private val oracleNftIdHex: String,
    private val chain: ErgoChain,
    private val oracleSecret: ByteArray,
    private val log: EventLog,
    private val nominalBoxValue: Long = NOMINAL_BOX_VALUE_NANO_ERG,
    private val minerFeeNanoErg: Long = MINER_FEE_NANO_ERG,
) {

    sealed interface PostResult

    /** The attestation is on its way: [boxId] is the recreated oracle box (tx output 0). */
    class Posted(val dealId: String, val boxId: String, val txId: String, val signedTx: SignedTransaction) : PostResult

    /** Another attestation is unconfirmed — the caller gets `409 in_flight`. */
    object InFlight : PostResult

    /** This dealId already has an attestation (local record or the chain says so). */
    object AlreadyPosted : PostResult

    /** Broadcast failed or was rejected; the entry stays READY and retryable. */
    class BroadcastFailed(val reason: String) : PostResult

    /** dealIds (hex) this poster has ever posted — the never-twice rule. */
    private val postedDealIds = ConcurrentHashMap.newKeySet<String>()

    /** (dealId hex, new box id) of the attestation awaiting on-chain confirmation. */
    @Volatile
    private var inFlight: Pair<String, String>? = null

    private val oracleSecretInt = BigInteger(1, oracleSecret)
    private val proverInput = DLogProtocol.DLogProverInput(oracleSecretInt)

    init {
        require(oracleSecret.size == 32) { "oracle secret must be 32 bytes, got ${oracleSecret.size}" }
    }

    /**
     * Clears the in-flight marker once the posted box is the live oracle box on
     * chain. Called before every post and from the health loop; the release
     * using the previous attestation must confirm before the next posting.
     */
    @Synchronized
    fun sweep() {
        val pending = inFlight ?: return
        val current = runCatching { chain.currentOracleBox() }.getOrNull() ?: return
        if (current.boxId.equals(pending.second, ignoreCase = true)) {
            inFlight = null
            log.info("attestation confirmed on chain dealId=${pending.first} boxId=${pending.second}")
        }
    }

    /** True while an attestation is posted but not yet confirmed on chain. */
    fun isInFlight(): Boolean = inFlight != null

    @Synchronized
    fun post(dealId: ByteArray): PostResult {
        require(dealId.size == 32) { "dealId must be 32 bytes, got ${dealId.size}" }
        val dealHex = dealId.toHex()
        if (dealHex in postedDealIds) return AlreadyPosted
        sweep()
        if (inFlight != null) return InFlight

        // Re-check the current box before signing: it must be the configured
        // oracle box (tree + NFT), and its R4 must not already name this deal.
        val boxData = chain.currentOracleBox()
        check(boxData.ergoTreeHex.equals(oracleErgoTreeHex, ignoreCase = true)) {
            "on-chain oracle box proposition does not match ORACLE_ERGO_TREE_HEX"
        }
        val nft = boxData.tokens.firstOrNull { it.first.equals(oracleNftIdHex, ignoreCase = true) }
        check(nft != null && nft.second == 1L) { "on-chain oracle box does not carry the oracle NFT" }
        val currentR4 = boxData.registerBytes(4)
        if (currentR4 != null && currentR4.contentEquals(dealId)) {
            postedDealIds.add(dealHex)
            return AlreadyPosted
        }

        val tree = JavaHelpers.decodeStringToErgoTree(oracleErgoTreeHex)
        val oracleInput = boxData.toErgoBox()
        val outValue = maxOf(boxData.value, nominalBoxValue)
        val topUp = outValue - boxData.value
        val feeBox = chain.fundingBox(minerFeeNanoErg + topUp + MIN_CHANGE_NANO_ERG).toErgoBox()
        val change = boxData.value + feeBox.value() - outValue - minerFeeNanoErg
        require(change == 0L || change >= MIN_CHANGE_NANO_ERG) {
            "change $change below minimum box value $MIN_CHANGE_NANO_ERG"
        }

        val recreation = SigmaInterop.candidate(
            outValue, tree, chain.currentHeight(),
            SigmaInterop.tokens(listOf(Tuple2.apply(hexToBytes(oracleNftIdHex), 1L))),
            SigmaInterop.byteRegs(listOf(Tuple2.apply(4, dealId))),
        )
        val outputs = mutableListOf(recreation)
        if (change > 0) {
            outputs += SigmaInterop.candidate(
                change, changeTree(), chain.currentHeight(),
                SigmaInterop.emptyTokens(), SigmaInterop.emptyRegs(),
            )
        }
        val unsignedTx = SigmaInterop.unsignedTx(listOf(oracleInput, feeBox), outputs)

        val extendedInputs = listOf(oracleInput, feeBox).map { ExtendedInputBox(it, SigmaInterop.emptyExt()) }
        val unsigned = UnsignedTransactionImpl(
            unsignedTx,
            extendedInputs,
            emptyList(),
            Address.fromSigmaBoolean(proverInput.publicImage(), NETWORK_TYPE).ergoAddress,
            OfflineStateContext(SigmaInterop.preHeader(chain.currentHeight(), System.currentTimeMillis())),
            offlineContext(),
            emptyList(),
        )
        val signed = ColdErgoClient(NETWORK_TYPE, coldParameters()).execute { ctx ->
            ctx.newProverBuilder().withDLogSecret(oracleSecretInt).build().sign(unsigned)
        }

        val txId = try {
            chain.broadcast(signed)
        } catch (e: Exception) {
            // Leave nothing marked: the entry stays READY and retryable (§4.5).
            log.warn("attestation broadcast failed dealId=$dealHex reason=${e.message}")
            return BroadcastFailed(e.message ?: "broadcast failed")
        }
        val newBoxId = signed.outputsToSpend[0].id.toString()
        postedDealIds.add(dealHex)
        inFlight = dealHex to newBoxId
        log.info("attestation posted dealId=$dealHex boxId=$newBoxId ergoTxId=$txId")
        return Posted(dealHex, newBoxId, txId, signed)
    }

    /** The oracle key's P2PK tree — the change output's destination. */
    private fun changeTree(): sigma.ast.ErgoTree =
        Address.fromSigmaBoolean(proverInput.publicImage(), NETWORK_TYPE).ergoAddress.script()

    companion object {
        /** Pilot runs on Ergo mainnet (owner decision 2026-10-24, mainnet-first like p2pgate). */
        val NETWORK_TYPE: NetworkType = NetworkType.MAINNET

        /** Protocol minimum miner fee: 0.001 ERG. */
        const val MINER_FEE_NANO_ERG: Long = 1_000_000L

        /** Nominal oracle box value the poster tops up to: 0.01 ERG. */
        const val NOMINAL_BOX_VALUE_NANO_ERG: Long = 10_000_000L

        /** Below this a change output is not worth creating. */
        const val MIN_CHANGE_NANO_ERG: Long = 1_000_000L

        /**
         * Full-node parameters for the cold client (the 3-arg ColdErgoClient
         * ctor leaves cost fields null, which the prover's interpreter
         * dereferences). Mainnet reference values, block version 1 — the same
         * block p2pgate's DevOracle/TxAssembly use.
         */
        fun coldParameters(): BlockchainParameters {
            val nodeInfo = NodeInfo()
            nodeInfo.network = NETWORK_TYPE.verboseName
            val params = Parameters()
            params.storageFeeFactor(1_250_000)
            params.minValuePerByte(360)
            params.maxBlockSize(1_048_576)
            params.maxBlockCost(10_000_000)
            params.blockVersion(1)
            params.tokenAccessCost(100)
            params.inputCost(2_000)
            params.dataInputCost(100)
            params.outputCost(100)
            nodeInfo.parameters(params)
            return NodeInfoParameters(nodeInfo)
        }

        /** Minimal state context: only the preheader is real (offline building). */
        private class OfflineStateContext(private val preHeader: sigma.PreHeader) : BlockchainStateContext() {
            override fun sigmaPreHeader(): sigma.PreHeader = preHeader
            override fun sigmaLastHeaders(): sigma.Coll<sigma.Header> =
                sigma.`package`.Colls().fromItems(
                    SigmaInterop.indexedSeq<sigma.Header>(emptyList()),
                    sigma.`package`.HeaderRType(),
                )

            override fun previousStateDigest(): sigma.Coll<Any> = JavaHelpers.collFrom(ByteArray(32))
        }

        /** Stub data source: appkit's UnsignedTransactionImpl wants a concrete context. */
        private class OfflineDataSource : BlockchainDataSource {
            override fun getParameters(): BlockchainParameters = coldParameters()
            override fun getLastBlockHeaders(n: Int, wait: Boolean): List<BlockHeader> = emptyList()
            override fun getBoxById(id: String, includeMempool: Boolean, includeMempoolSpent: Boolean): InputBox =
                throw UnsupportedOperationException("offline build")
            override fun sendTransaction(tx: SignedTransaction): String =
                throw UnsupportedOperationException("offline build")
            override fun getUnspentBoxesFor(address: Address, offset: Int, limit: Int): List<InputBox> = emptyList()
            override fun getUnconfirmedUnspentBoxesFor(address: Address, offset: Int, limit: Int): List<InputBox> = emptyList()
            override fun getUnconfirmedTransactions(offset: Int, limit: Int): List<Transaction> = emptyList()
        }

        private fun offlineContext(): BlockchainContextImpl =
            BlockchainContextImpl(OfflineDataSource(), NETWORK_TYPE)
    }
}

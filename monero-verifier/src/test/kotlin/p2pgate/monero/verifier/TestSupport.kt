package p2pgate.monero.verifier

import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.SignedTransaction
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.SigmaBridge
import p2pgate.monero.DealTermsV2
import p2pgate.monero.Hashes
import p2pgate.monero.MoneroAddress
import sigmastate.crypto.DLogProtocol
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared test support: vector addresses (from
 * `oracle-monero/src/test/resources/vectors/monero-vectors.json`), a deal-terms
 * builder, and the RPC/chain/log fakes. No network, no real keys.
 */
object TestSupport {

    // Addresses copied from the frozen phase-0 vector file.
    const val MAINNET_1 = "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm"
    const val MAINNET_2 = "44Kbx4sJ7JDRDV5aAhLJzQCjDz2ViLRduE3ijDZu3osWKBjMGkV1XPk4pfDUMqt1Aiezvephdqm6YD19GKFD9ZcXVUTp6BW"
    const val MAINNET_INTEGRATED = "4BxSHvcgTwu25WooY4BVmgdcKwZu5EksVZSZkDd6ooxSVVqQ4ubxXkhLF6hEqtw96i9cf3cVfLw8UWe95bdDKfRQeYtPwLm1Jiw7AKt2LY"
    const val TESTNET_1 = "9ujeXrjzf7bfeK3KZdCqnYaMwZVFuXemPU8Ubw335rj2FN1CdMiWNyFV3ksEfMFvRp9L9qum5UxkP5rN9aLcPxbH1au4WAB"

    const val QUOTE_EXPIRY = 1_900_000_000L
    const val NOW_MS = 1_800_000_000_000L

    val ORACLE_SECRET = ByteArray(32) { (it * 11 + 7).toByte() }
    val ORACLE_NFT_ID = ByteArray(32) { (it * 13 + 1).toByte() }

    private val oracleSecretInt = BigInteger(1, ORACLE_SECRET)

    /** 33-byte compressed secp256k1 point of [secret]. */
    fun publicKey(secret: ByteArray): ByteArray = SigmaBridge.ecpEncoded(
        SigmaBridge.ecp(DLogProtocol.DLogProverInput(BigInteger(1, secret))),
        true,
    )

    /** The vendored oracle.es compiled with the test oracle's NFT and key. */
    val oracleTreeHex: String by lazy {
        val tree = ContractCompiler.compileResource(
            "oracle.es",
            mapOf(
                "ORACLE_NFT_ID" to ConstValue.Bytes(ORACLE_NFT_ID),
                "ORACLE_KEY" to ConstValue.Bytes(publicKey(ORACLE_SECRET)),
            ),
        )
        tree.bytes().toHex()
    }

    /** The oracle key's P2PK tree — the funding/fee box's script. */
    val oracleP2pkTreeHex: String by lazy {
        Address.fromSigmaBoolean(
            DLogProtocol.DLogProverInput(oracleSecretInt).publicImage(),
            Poster.NETWORK_TYPE,
        ).ergoAddress.script().bytes().toHex()
    }

    val oracleNftHex: String = ORACLE_NFT_ID.toHex()

    fun oracleChainBox(value: Long = 10_000_000L, r4: ByteArray? = null): ErgoBoxData = ErgoBoxData(
        boxId = "aa".repeat(32),
        transactionId = "bb".repeat(32),
        index = 0,
        value = value,
        creationHeight = 900,
        ergoTreeHex = oracleTreeHex,
        tokens = listOf(oracleNftHex to 1L),
        registers = if (r4 == null) emptyMap() else mapOf(4 to r4),
    )

    fun fundingBox(value: Long = 100_000_000L): ErgoBoxData = ErgoBoxData(
        boxId = "cc".repeat(32),
        transactionId = "dd".repeat(32),
        index = 1,
        value = value,
        creationHeight = 900,
        ergoTreeHex = oracleP2pkTreeHex,
        tokens = emptyList(),
    )

    fun config(): Config = Config(
        moneroNetwork = p2pgate.monero.Network.MAINNET,
        moneroDaemonUrl = "http://daemon.invalid",
        moneroWalletRpcUrl = "http://wallet.invalid",
        ergoNodeUrl = "http://node.invalid",
        ergoExplorerUrl = "http://explorer.invalid",
        oracleKeystoreFile = "unused.keystore",
        oracleKeystorePass = "unused",
        oracleBoxId = "aa".repeat(32),
        oracleErgoTreeHex = oracleTreeHex,
        oracleNftId = oracleNftHex,
        watchToken = "test-watch-token",
    )

    fun makeTerms(
        address: String,
        nonce: ByteArray = ByteArray(16) { it.toByte() },
        amount: ULong = 1_000_000_000_000uL,
        quoteExpiry: Long = QUOTE_EXPIRY,
    ): DealTermsV2 {
        val info = MoneroAddress.decodeAddress(address)
        val recipientHash = Hashes.recipientHash(info, nonce, amount)
        return DealTermsV2(
            dealNonce = nonce,
            amount = amount,
            fiatAmount = 1_000uL,
            fiatCurrency = "USD".encodeToByteArray(),
            buyerPubKey = publicKey(ByteArray(32) { (it * 3 + 1).toByte() }),
            sellerPubKey = publicKey(ByteArray(32) { (it * 5 + 2).toByte() }),
            quoteExpiry = quoteExpiry,
            recipientHash = recipientHash,
        )
    }
}

class FakeDaemonRpc(
    var height: Long = 2_000,
    var targetHeight: Long = 2_000,
) : MoneroDaemonRpc {
    val txs = mutableMapOf<String, DaemonTx>()
    val headers = mutableMapOf<Long, DaemonBlockHeader>()

    override suspend fun getTransactions(txids: List<String>): List<DaemonTx> = txids.mapNotNull { txs[it] }
    override suspend fun getInfo(): DaemonInfo = DaemonInfo(height, targetHeight)
    override suspend fun getBlockHeaderByHeight(height: Long): DaemonBlockHeader =
        headers[height] ?: throw MoneroRpcException("no block header at height $height")
}

class FakeWalletRpc(
    var result: TxProofResult = TxProofResult(good = true, inPool = false, received = 1_000_000_000_000uL),
) : MoneroWalletRpc {
    var alive = true

    override suspend fun checkTxProof(txid: String, address: String, message: String, proof: String): TxProofResult = result
    override suspend fun getHeight(): Long =
        if (alive) 2_000L else throw MoneroRpcException("wallet rpc down")
}

class FakeErgoChain(
    var oracleBox: ErgoBoxData,
    var funding: ErgoBoxData,
    var height: Int = 1_000,
) : ErgoChain {
    val broadcasted = mutableListOf<SignedTransaction>()
    var failBroadcast = false

    override fun currentOracleBox(): ErgoBoxData = oracleBox
    override fun fundingBox(minValueNanoErg: Long): ErgoBoxData {
        check(funding.value >= minValueNanoErg) { "fake funding box too small" }
        return funding
    }

    override fun currentHeight(): Int = height

    override fun broadcast(tx: SignedTransaction): String {
        if (failBroadcast) throw RuntimeException("node rejected the transaction")
        broadcasted += tx
        return tx.id
    }
}

class RecordingEventLog : EventLog {
    val lines = mutableListOf<String>()
    override fun info(message: String) {
        lines += message
    }

    override fun warn(message: String) {
        lines += message
    }
}

/** A wired pipeline harness: config, store, fakes, poster and pipeline. */
class PipelineHarness(
    val clock: AtomicLong = AtomicLong(TestSupport.NOW_MS),
    walletResult: TxProofResult = TxProofResult(good = true, inPool = false, received = 1_000_000_000_000uL),
) {
    val config = TestSupport.config()
    val store = InMemoryWatchStore()
    val daemon = FakeDaemonRpc()
    val wallet = FakeWalletRpc(walletResult)
    val chain = FakeErgoChain(TestSupport.oracleChainBox(), TestSupport.fundingBox())
    val log = RecordingEventLog()
    val poster = Poster(
        TestSupport.oracleTreeHex, TestSupport.oracleNftHex, chain, TestSupport.ORACLE_SECRET, log,
    )
    val pipeline = Pipeline(config, store, daemon, wallet, poster, log, clock = { clock.get() })

    /** Registers a valid watch entry; returns the dealId hex. */
    fun registerValid(
        address: String = TestSupport.MAINNET_1,
        amount: ULong = 1_000_000_000_000uL,
        nonce: ByteArray = ByteArray(16) { it.toByte() },
        expiresAt: Long = TestSupport.QUOTE_EXPIRY,
    ): String {
        val terms = TestSupport.makeTerms(address, nonce, amount)
        val result = pipeline.register(terms.encode().toHex(), address, amount.toString(), expiresAt, null)
        check(result is Pipeline.RegisterResult.Registered) { "registration failed: $result" }
        return result.dealId
    }
}

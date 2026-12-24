package p2pgate.rosen.service

import org.ergoplatform.appkit.Address
import p2pgate.monero.MoneroAddress
import p2pgate.monero.Network
import p2pgate.monero.verifier.HttpMoneroWalletRpc
import p2pgate.rosen.connector.bitcoin.BitcoinEvidenceRpc
import p2pgate.rosen.connector.firo.FiroEvidenceRpc
import p2pgate.rosen.connector.parano1d.Parano1dEvidenceRpc
import p2pgate.rosen.connector.parano1d.Parano1dWalletRpc
import p2pgate.rosen.connector.tron.TronAddress
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.offchain.RosenMonero
import p2pgate.rosen.offchain.hexToBytes

interface AddressProvider {
    val chainKeys: Map<Int, String>
    suspend fun commitment(chainId: Int, fieldTag: Int, address: String, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray
    suspend fun depositAddress(chainId: Int): String
}

class DefaultAddressProvider(
    override val chainKeys: Map<Int, String>,
    private val moneroNetwork: Network,
    private val moneroWallet: HttpMoneroWalletRpc? = null,
    private val bitcoinRpc: BitcoinEvidenceRpc? = null,
    private val configuredDeposits: Map<Int, String> = emptyMap(),
    private val firoRpc: FiroEvidenceRpc? = null,
    private val parano1dRpc: Parano1dEvidenceRpc? = null,
    private val parano1dWallet: Parano1dWalletRpc? = null,
) : AddressProvider {
    override suspend fun commitment(chainId: Int, fieldTag: Int, address: String, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray {
        require(address.isNotBlank() && amount > 0)
        return when (chainKeys[chainId] ?: error("unsupported chain $chainId")) {
            "monero" -> {
                val info = MoneroAddress.decodeAddress(address)
                require(info.network == moneroNetwork) { "wrong Monero network" }
                val field = when (fieldTag) {
                    0 -> RosenMonero.AddressField.SOURCE
                    1 -> RosenMonero.AddressField.SERVICE_DEPOSIT
                    2 -> RosenMonero.AddressField.RECEIVING
                    else -> error("invalid address field")
                }
                RosenMonero.addressCommitment(info, field, vaultId, nonce, amount)
            }
            "ergo" -> ChainRecipient.commitment("ergo", chainId, fieldTag, vaultId, nonce, Address.create(address).ergoAddress.script().bytes(), amount)
            "bitcoin" -> {
                val script = bitcoinRpc?.validateAddress(address) ?: error("invalid Bitcoin address")
                ChainRecipient.commitment("bitcoin", chainId, fieldTag, vaultId, nonce, script.hexToBytes(), amount)
            }
            "firo" -> {
                val script = firoRpc?.validateAddress(address) ?: error("invalid transparent Firo address")
                ChainRecipient.commitment("firo", chainId, fieldTag, vaultId, nonce, script.hexToBytes(), amount)
            }
            "parano1d" -> {
                val validated = parano1dRpc?.validateAddress(address) ?: error("invalid Parano1d address")
                require(address == validated.canonical) { "non-canonical Parano1d address" }
                ChainRecipient.commitment("parano1d", chainId, fieldTag, vaultId, nonce, validated.owner, amount)
            }
            "tron" -> ChainRecipient.commitment("tron", chainId, fieldTag, vaultId, nonce, TronAddress.decode(address), amount)
            "ethereum" -> {
                val normalized = address.removePrefix("0x").lowercase()
                require(normalized.length == 40 && normalized.all { it in '0'..'9' || it in 'a'..'f' }) { "invalid Ethereum address" }
                ChainRecipient.commitment("ethereum", chainId, fieldTag, vaultId, nonce, normalized.hexToBytes(), amount)
            }
            else -> error("unsupported chain $chainId")
        }
    }

    override suspend fun depositAddress(chainId: Int): String = when (chainKeys[chainId]) {
        "monero" -> moneroWallet?.createAddress() ?: configuredDeposits[chainId]?.takeIf { it.isNotBlank() }
            ?: error("Monero wallet or deposit address is required")
        "parano1d" -> parano1dWallet?.nextAddress() ?: error("Parano1d wallet is required for a fresh deposit address")
        else -> configuredDeposits[chainId]?.takeIf { it.isNotBlank() } ?: error("no deposit address configured for chain $chainId")
    }
}

data class QuotePairPolicy(
    val sourceChain: Int,
    val sourceAsset: String,
    val destinationChain: Int,
    val destinationAsset: String,
    val receiveNumerator: Long,
    val receiveDenominator: Long,
    val payoutAmount: Long,
    val minimumSourceAmount: Long,
    val maximumSourceAmount: Long,
) {
    init {
        require(receiveNumerator > 0 && receiveDenominator > 0 && payoutAmount > 0)
        require(minimumSourceAmount > 0 && maximumSourceAmount >= minimumSourceAmount)
    }
}

interface QuotePolicy {
    val pairs: List<QuotePairPolicy>
    fun quote(quoteId: String, request: QuoteRequestBody, vaultId: String, sourcePoolId: String, destinationPoolId: String, expiresAt: Long): QuoteOption?
}

class StaticQuotePolicy(override val pairs: List<QuotePairPolicy>, private val quoteLifetimeSeconds: Long = 300) : QuotePolicy {
    init {
        require(quoteLifetimeSeconds in 30..3600)
        require(pairs.isNotEmpty())
    }

    override fun quote(quoteId: String, request: QuoteRequestBody, vaultId: String, sourcePoolId: String, destinationPoolId: String, expiresAt: Long): QuoteOption? {
        val pair = pairs.singleOrNull {
            it.sourceChain == request.sourceChain && it.sourceAsset == request.sourceAsset &&
                it.destinationChain == request.destinationChain && it.destinationAsset == request.destinationAsset
        } ?: return null
        val sourceAmount = request.sourceAmount.toLongOrNull()?.takeIf { it > 0 } ?: return null
        if (sourceAmount !in pair.minimumSourceAmount..pair.maximumSourceAmount) return null
        val receive = Math.multiplyExact(sourceAmount, pair.receiveNumerator) / pair.receiveDenominator
        if (receive <= 0) return null
        return QuoteOption(
            quoteId, vaultId, request.sourceChain, request.sourceAsset, request.sourceAmount,
            request.destinationChain, request.destinationAsset, receive.toString(), sourcePoolId, destinationPoolId,
            pair.payoutAmount.toString(), "0", expiresAt.toString(),
        )
    }

    fun expiresAt(now: Long): Long = now + quoteLifetimeSeconds
}

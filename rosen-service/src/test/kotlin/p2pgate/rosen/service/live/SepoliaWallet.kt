package p2pgate.rosen.service.live

import java.math.BigInteger
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import p2pgate.monero.Keccak256
import p2pgate.rosen.evidence.JsonRpcHttpClient
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class SepoliaWallet(
    secret: BigInteger,
    private val rpc: JsonRpcHttpClient,
    private val chainId: BigInteger = BigInteger.valueOf(11_155_111),
) {
    private val curve = CustomNamedCurves.getByName("secp256k1")
    private val parameters = ECDomainParameters(curve.curve, curve.g, curve.n, curve.h)
    private val privateKey = ECPrivateKeyParameters(secret, parameters)
    private val publicKey = parameters.g.multiply(secret).getEncoded(false)
    val address: String = Keccak256.digest(publicKey.copyOfRange(1, publicKey.size)).copyOfRange(12, 32).toHex()

    suspend fun nativeBalance(): BigInteger = quantity(rpc.call("eth_getBalance", JsonArray(listOf(JsonPrimitive(address), JsonPrimitive("latest")))).jsonPrimitive.content)
    suspend fun tokenBalance(token: String): BigInteger = call(token, "70a08231" + word(address))
    suspend fun nonce(): BigInteger = quantity(rpc.call("eth_getTransactionCount", JsonArray(listOf(JsonPrimitive(address), JsonPrimitive("pending")))).jsonPrimitive.content)

    suspend fun giveMeTokens(token: String, amount: BigInteger): String = send(token, "f5e3f1f7" + word(amount))

    suspend fun transferToken(token: String, recipient: String, amount: BigInteger): String =
        send(token, "a9059cbb" + word(recipient) + word(amount))

    suspend fun waitForTransaction(txid: String, confirmations: Long = 2, timeoutMs: Long = 600_000): Long {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val receipt = rpc.call("eth_getTransactionReceipt", JsonArray(listOf(JsonPrimitive(txid))))
            if (receipt !is kotlinx.serialization.json.JsonNull) {
                val block = receipt.jsonObject["blockNumber"]?.jsonPrimitive?.content ?: error("transaction is pending")
                val inclusion = quantity(block).toLong()
                val head = quantity(rpc.call("eth_blockNumber").jsonPrimitive.content).toLong()
                if (head - inclusion + 1 >= confirmations) return inclusion
            }
            delay(3_000)
        }
        error("timed out waiting for Sepolia transaction $txid")
    }

    private suspend fun send(to: String, data: String): String {
        val nonce = nonce()
        val transaction = buildJsonObject {
            put("from", JsonPrimitive(address))
            put("to", JsonPrimitive(to))
            put("data", JsonPrimitive("0x$data"))
        }
        val estimate = rpc.call("eth_estimateGas", JsonArray(listOf(transaction)))
        val gasLimit = quantity(estimate.jsonPrimitive.content) * BigInteger.valueOf(120) / BigInteger.valueOf(100)
        val priority = quantity(rpc.call("eth_maxPriorityFeePerGas").jsonPrimitive.content)
        val maxFee = priority * BigInteger.valueOf(20)
        val toBytes = to.removePrefix("0x").hexToBytes()
        val dataBytes = data.hexToBytes()
        val fields = listOf(chainId, nonce, priority, maxFee, gasLimit, toBytes, BigInteger.ZERO, dataBytes, emptyList<Any>())
        val signature = sign(fields)
        val signedFields = fields + listOf(BigInteger.valueOf(signature.recoveryId.toLong()), signature.r, signature.s)
        val raw = encode(signedFields)
        val expectedId = "0x" + Keccak256.digest(raw).toHex()
        val submitted = rpc.call("eth_sendRawTransaction", JsonArray(listOf(JsonPrimitive("0x02" + raw.toHex())))).jsonPrimitive.content
        require(submitted == expectedId) { "Sepolia returned a different transaction id" }
        return submitted
    }

    private suspend fun call(to: String, data: String): BigInteger {
        val transaction = buildJsonObject {
            put("to", JsonPrimitive(to))
            put("data", JsonPrimitive("0x$data"))
        }
        val response = rpc.call("eth_call", JsonArray(listOf(transaction, JsonPrimitive("latest"))))
        return quantity(response.jsonPrimitive.content)
    }

    private fun sign(fields: List<Any>): Signature {
        val hash = Keccak256.digest(encode(fields))
        val signer = ECDSASigner()
        signer.init(true, privateKey)
        val signature = signer.generateSignature(hash)
        val r = signature[0]
        var s = signature[1]
        val recoveryFlip = s > parameters.n.shiftRight(1)
        if (recoveryFlip) s = parameters.n.subtract(s)
        for (recovery in 0..3) {
            val candidate = recovery xor if (recoveryFlip) 1 else 0
            if (publicKey.contentEquals(recover(hash, r, s, candidate))) {
                return Signature(r, s, candidate)
            }
        }
        error("cannot determine Sepolia signature recovery id")
    }

    private fun recover(hash: ByteArray, r: BigInteger, s: BigInteger, recovery: Int): ByteArray {
        val x = r.add(parameters.n.multiply(BigInteger.valueOf((recovery / 2).toLong())))
        val p = curve.curve.field.characteristic
        val alpha = x.modPow(BigInteger.valueOf(3), p).add(BigInteger.valueOf(7)).mod(p)
        val beta = alpha.modPow(p.add(BigInteger.ONE).shiftRight(2), p)
        val y = if (beta.testBit(0) == (recovery and 1 == 1)) beta else p.subtract(beta)
        val point = curve.curve.createPoint(x, y)
        val rInverse = r.modInverse(parameters.n)
        val sInverse = s.modInverse(parameters.n)
        val e = BigInteger(1, hash)
        val u1 = e.negate().multiply(rInverse).mod(parameters.n)
        val u2 = s.multiply(rInverse).mod(parameters.n)
        val q = parameters.g.multiply(u1).add(point.multiply(u2))
        return q.getEncoded(false)
    }

    private fun encode(value: Any): ByteArray = when (value) {
        is ByteArray -> if (value.isEmpty()) byteArrayOf(0x80.toByte()) else if (value.size == 1 && value[0].toInt() and 0xff < 0x80) value else lengthPrefixed(value.size, 0x80) + value
        is BigInteger -> encode(minimalBytes(value))
        is List<*> -> lengthPrefixed(value.sumOf { item -> encode(item as Any).size }, 0xc0) + value.flatMap { item -> encode(item as Any).toList() }.toByteArray()
        else -> error("unsupported RLP value")
    }

    private fun lengthPrefixed(length: Int, offset: Int): ByteArray {
        require(length >= 0)
        if (length <= 55) return byteArrayOf((offset + length).toByte())
        val size = minimalBytes(BigInteger.valueOf(length.toLong()))
        return byteArrayOf((offset + 55 + size.size).toByte()) + size
    }

    private fun minimalBytes(value: BigInteger): ByteArray {
        if (value == BigInteger.ZERO) return ByteArray(0)
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    private fun word(value: BigInteger): String = minimalBytes(value).toHex().padStart(64, '0')
    private fun word(address: String): String = address.removePrefix("0x").padStart(64, '0')
    private fun quantity(value: String): BigInteger = BigInteger(value.removePrefix("0x"), 16)
    private data class Signature(val r: BigInteger, val s: BigInteger, val recoveryId: Int)
}

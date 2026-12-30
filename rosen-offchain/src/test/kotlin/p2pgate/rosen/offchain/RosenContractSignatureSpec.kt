package p2pgate.rosen.offchain

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.bouncycastle.asn1.sec.SECNamedCurves
import p2pgate.dealprotocol.Blake2b256

/** The contracts accept signatures that [RosenSchnorr.verify] refuses. The compiled contracts check every transaction before the index does. */
class RosenContractSignatureSpec {
    private val env = RosenFactoryContractSpec().FactoryEnvironment()
    private val indexer = env.indexer
    private val vaultId = env.vaultIdBytes().toHex()
    private val digest = ByteArray(32) { 9 }

    @Test
    fun `commit with unusual service and operator signatures`() {
        val terms = terms()
        val (tree, proof) = env.commitTreeUpdate(terms)
        val serviceMessage = RosenProtocol.serviceMessage(terms.encode())
        val stampMessage = RosenProtocol.preDealMessage(env.attestationPoolIdBytes(), terms.dealId)
        val commit = RosenTransactionFactory.commit(
            indexer, terms, RosenSchnorr.sign(env.ownerBigInteger(), serviceMessage), env.quorum(stampMessage), tree, proof, "commit", 1000,
        )
        val commits = unusualSignatures(env.ownerBigInteger(), serviceMessage).mapValues { commit.withServiceSignature(it.value) } +
            unusualSignatures(env.operatorBigInteger(0), stampMessage).map { "operator ${it.key}" to commit.withOperatorSignature(4, it.value) }

        checkEach(commits) { env.verifyCommit(it) }
        val wrong = RosenSchnorr.sign(env.ownerBigInteger(), stampMessage) + 0
        assertFalse(env.verifyCommit(commit.withServiceSignature(wrong)))
        assertFalse(indexer.apply(commit.withServiceSignature(wrong)))
    }

    @Test
    fun `source report with unusual operator signatures`() {
        val deal = env.deal(status = 0).also { indexer.deals[it.id] = TrackedDeal(it) }
        val message = RosenProtocol.paymentMessage(env.sourcePoolIdBytes(), deal.bytes(4), 0, digest, 990)
        val report = RosenTransactionFactory.sourceReport(indexer, deal, env.feeInput(), digest, 990, env.quorum(message), "report", 1000)
        val tracker = report.dataInputs.single()
        val identityKey = tracker.copy(registers = tracker.registers + (4 to BytesListValue(listOf(ByteArray(33)) + tracker.byteLists(4).drop(1))))
        // The response of a signature under this key equals the nonce.
        val identityKeySignature = RosenSchnorr.publicKey(BigInteger.TWO) + BigInteger.TWO.toByteArray().unsigned32()
        val reports = unusualSignatures(env.operatorBigInteger(0), message).mapValues { report.withOperatorSignature(5, it.value) } +
            ("identity key" to report.withOperatorSignature(5, identityKeySignature).copy(dataInputs = listOf(identityKey)))

        checkEach(reports) { env.verifyAction(env.sourceTree(), 2, it, longVars = setOf(3), byteVars = setOf(0, 1, 6)) }
    }

    @Test
    fun `service merge with unusual operator signatures`() {
        val deal = env.deal(status = 1).also { indexer.deals[it.id] = TrackedDeal(it) }
        val message = RosenProtocol.paymentMessage(env.destinationPoolIdBytes(), deal.bytes(4), 1, digest, 990)
        val merge = RosenTransactionFactory.serviceMerge(indexer, deal, env.feeInput(), digest, 990, env.quorum(message), "merge", 1000)

        checkEach(unusualSignatures(env.operatorBigInteger(0), message).mapValues { merge.withOperatorSignature(5, it.value) }) { env.verifyServiceMerge(it) }
    }

    @Test
    fun `dissolution takes signatures of 65 bytes only`() {
        env.installPermits()
        val message = RosenProtocol.dissolveMessage(env.sourcePoolIdBytes(), env.formedPoolWithRealId().id.hexToBytes())
        val dissolution = RosenTransactionFactory.dissolvePool(indexer, env.sourceIdHex, env.feeInput(), env.quorum(message), "dissolve", 1001)
        val snapshot = indexer.snapshot()

        unusualSignatures(env.operatorBigInteger(0), message).forEach { (name, signature) ->
            indexer.restore(snapshot)
            val candidate = dissolution.withOperatorSignature(2, signature)
            assertTrue(env.verifyDissolve(candidate) == (signature.size == 65), name)
            assertTrue(indexer.apply(candidate) == (signature.size == 65), name)
        }
    }

    private fun checkEach(transactions: Map<String, ChainTransaction>, contractAccepts: (ChainTransaction) -> Boolean) {
        val snapshot = indexer.snapshot()
        val vault = indexer.vaults.getValue(vaultId).box
        transactions.forEach { (name, tx) ->
            assertTrue(contractAccepts(tx), "contract: $name")
            assertTrue(indexer.apply(tx), "index: $name")
            indexer.restore(snapshot)
            indexer.vaults[vaultId] = TrackedVault(vault)
        }
    }

    /** The first two can be made from any valid signature. The last one needs the secret key. */
    private fun unusualSignatures(secret: BigInteger, message: ByteArray): Map<String, ByteArray> {
        val leadingZero = generateSequence(BigInteger.ONE) { it + BigInteger.ONE }.map { RosenSchnorr.signWithNonce(secret, message, it) }.first { it[33] == 0.toByte() }
        val identity = ByteArray(33)
        val challenge = BigInteger(1, Blake2b256.digest(identity, message, RosenSchnorr.publicKey(secret)))
        val response = (challenge * secret).mod(SECNamedCurves.getByName("secp256k1").n)
        return mapOf(
            "appended byte" to RosenSchnorr.sign(secret, message) + 0,
            "response without its leading zero" to leadingZero.copyOf(33) + leadingZero.copyOfRange(34, 65),
            "identity nonce" to identity + response.toByteArray().unsigned32(),
        )
    }

    private fun ChainTransaction.withServiceSignature(signature: ByteArray): ChainTransaction = copy(context = context + (0 to context.getValue(0) + (2 to signature)))

    private fun ChainTransaction.withOperatorSignature(variable: Int, signature: ByteArray): ChainTransaction =
        copy(signatureLists = mapOf(0 to mapOf(variable to listOf(signature) + signatureLists.getValue(0).getValue(variable).drop(1))))

    private fun terms() = RosenDealTerms(
        env.vaultIdBytes(), 1, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, env.backupRecipientHash(),
        100_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100,
        env.sourcePoolIdBytes(), env.destinationPoolIdBytes(), 100_000, 2_000_000,
    )
}

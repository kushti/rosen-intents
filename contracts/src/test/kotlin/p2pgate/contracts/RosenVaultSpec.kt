package p2pgate.contracts

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import org.junit.jupiter.api.Test
import scala.Tuple2
import sigma.ast.ErgoTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigmastate.crypto.DLogProtocol
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun <A, B> t(a: A, b: B): Tuple2<A, B> = Tuple2.apply(a, b)
private fun reg(id: Int, value: sigma.ast.EvaluatedValue<out sigma.ast.SType>) = t(SigmaBridge.regId(id), value)

private fun withTokenAmount(box: ErgoBoxCandidate, index: Int, amount: Long): ErgoBoxCandidate {
    val tokens = box.additionalTokens()
    return SigmaBridge.candidate(
        box.value(), box.ergoTree(), box.creationHeight(),
        tokens.updated(index, t(tokens.apply(index)._1(), amount)), box.additionalRegisters(),
    )
}

class RosenVaultSpec {

    @Test
    fun `vault and deal compile under both network prefixes`() {
        for (prefix in byteArrayOf(
            ContractParams.NETWORK_PREFIX_MAINNET,
            ContractParams.NETWORK_PREFIX_TESTNET,
        )) {
            ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
                "DEAL_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000L),
                "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
                "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
                "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720L),
                "UI_FEE_BPS" to ConstValue.LongNum(5L),
                "UI_RECIPIENT_HASH" to ConstValue.Bytes(ByteArray(32) { 8 }),
            ), prefix)
            val actionNfts = (0..4).map { action -> ByteArray(32) { (20 + action).toByte() } }
            val dealTree = ContractCompiler.compileResourceV6("rosen_deal.es", mapOf(
                "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(actionNfts[0]),
                "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(actionNfts[1]),
                "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[2]),
                "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[3]),
                "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(actionNfts[4]),
            ), prefix)
            for (action in 0..4) {
                ContractCompiler.compileResourceV6(ROSEN_DEAL_ACTION_RESOURCES[action], mapOf(
                    ROSEN_DEAL_ACTION_NFT_CONSTANTS[action] to ConstValue.Bytes(actionNfts[action]),
                    "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dealTree.bytes())),
                    "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                    "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                    "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                    "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
                    "UI_FEE_BPS" to ConstValue.LongNum(5L),
                ), prefix)
            }
        }
    }

    @Test
    fun `compiled vault script fits proposition limit`() {
        val size = RosenCommitFixture().vaultTree.bytes().size
        assertTrue(size <= 4096, "Compiled vault script is $size bytes")
    }

    @Test
    fun `disabled vault actions reject arbitrary draining`() {
        for (action in listOf(1, 5)) {
            val fixture = RosenCommitFixture()
            val drain = SigmaBridge.candidate(
                1L, fixture.vaultTree, 1000, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs(),
            )
            assertFalse(fixture.verify(
                vars = mapOf(0 to SigmaBridge.byteConst(action * 10)),
                outputs = listOf(drain),
            ), "action $action drained the vault")
        }
    }

    @Test
    fun `withdrawal announcement requires owner and exact vault preservation`() {
        assertTrue(RosenWithdrawalFixture().verifyAnnouncement())
        assertTrue(RosenWithdrawalFixture(flags = 1L, newAnnouncedHeight = 1001L).verifyAnnouncement())
        assertFalse(RosenWithdrawalFixture().verifyAnnouncement(secrets = emptyList()))
        assertFalse(RosenWithdrawalFixture().verifyAnnouncement(secrets = listOf(DLogProtocol.DLogProverInput(BigInteger.TWO))))
        assertFalse(RosenWithdrawalFixture(announcedHeight = 900L).verifyAnnouncement())
        assertFalse(RosenWithdrawalFixture(newAnnouncedHeight = 999L).verifyAnnouncement())

        val fx = RosenWithdrawalFixture()
        val original = fx.announcementOutput()
        val wrongScript = SigmaBridge.candidate(
            original.value(), fx.driver.p2pkTree, original.creationHeight(), original.additionalTokens(), original.additionalRegisters(),
        )
        val wrongValue = SigmaBridge.candidate(
            original.value() - 1L, original.ergoTree(), original.creationHeight(), original.additionalTokens(), original.additionalRegisters(),
        )
        val wrongTokens = withTokenAmount(original, 1, 999_999L)
        val wrongOwner = fx.announcementOutput(register = 4 to SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(fx.otherOwner))))
        val wrongTree = fx.announcementOutput(register = 5 to SigmaBridge.avlConst(SigmaBridge.avlEmptyInsertOnly(40, 32).tree()))
        val wrongNonce = fx.announcementOutput(register = 6 to SigmaBridge.longConst(0L))
        val wrongState = fx.announcementOutput(register = 8 to longsConst(0L, 1L))
        val wrongPool = fx.announcementOutput(register = 9 to SigmaBridge.bytesConst(ByteArray(32) { 9 }))
        for (output in listOf(wrongScript, wrongValue, wrongTokens, wrongOwner, wrongTree, wrongNonce, wrongState, wrongPool)) {
            assertFalse(fx.verifyAnnouncement(outputs = listOf(output)))
        }
    }

    @Test
    fun `complete withdrawal enforces announcement delay and owner`() {
        assertTrue(RosenWithdrawalFixture(announcedHeight = 1000L).verifyCompletion())
        assertTrue(RosenWithdrawalFixture(announcedHeight = 1000L, flags = 1L).verifyCompletion())
        assertTrue(RosenWithdrawalFixture(announcedHeight = 1000L, outstanding = 100_000L, dealTokens = 1L).verifyCompletion())
        assertFalse(RosenWithdrawalFixture(announcedHeight = 1000L).verifyCompletion(height = 6040))
        assertFalse(RosenWithdrawalFixture().verifyCompletion())
        assertFalse(RosenWithdrawalFixture(announcedHeight = Long.MAX_VALUE).verifyCompletion())
        assertFalse(RosenWithdrawalFixture(announcedHeight = 1000L).verifyCompletion(secrets = emptyList()))
        assertFalse(RosenWithdrawalFixture(announcedHeight = 1000L).verifyCompletion(
            secrets = listOf(DLogProtocol.DLogProverInput(BigInteger.TWO)),
        ))
    }

    @Test
    fun `compiled deal script fits proposition limit`() {
        val size = RosenMergeFixture(action = 2).dealTree.bytes().size
        assertTrue(size <= 4096, "Compiled deal script is $size bytes")
    }

    @Test
    fun `compiled deal action scripts fit proposition limit`() {
        for (action in 0..4) {
            val size = RosenMergeFixture(action = action).actionTree.bytes().size
            assertTrue(size <= 4096, "Compiled ${ROSEN_DEAL_ACTION_RESOURCES[action]} is $size bytes")
        }
    }

    @Test
    fun `commit accepts trailing bytes in service and attestation signatures`() {
        val fx = RosenCommitFixture()
        val extendedAttestations = fx.attestationSignatures.mapIndexed { index, signature ->
            if (index == 0) signature + byteArrayOf(1, 2, 3) else signature
        }
        assertTrue(fx.verify(vars = fx.vars() +
            (2 to SigmaBridge.bytesConst(fx.serviceSignature + byteArrayOf(4, 5))) +
            (4 to bytesCollConst(extendedAttestations))))
    }

    @Test
    fun `commit accepts unsigned scalars with high bit set`() {
        val fx = RosenCommitFixture()
        val highService = Schnorr.sign(fx.owner.w(), SERVICE_DOMAIN + fx.termsForSigning(), requireHigh = true)
        val highAttestations = fx.attestationSignatures.mapIndexed { index, signature ->
            if (index == 0) Schnorr.sign(fx.operators[0].w(), fx.attestationMessage, requireHigh = true) else signature
        }
        assertTrue(fx.verify(vars = fx.vars() +
            (2 to SigmaBridge.bytesConst(highService)) +
            (4 to bytesCollConst(highAttestations))))
    }

    @Test
    fun `valid commit passes prover and interpreter`() {
        assertTrue(RosenCommitFixture().verify())
    }

    @Test
    fun `commit rejects wrong service signature`() {
        val fx = RosenCommitFixture()
        val wrong = Schnorr.sign(fx.owner.w(), "wrong message".toByteArray())
        assertFalse(fx.verify(vars = fx.vars() + (2 to SigmaBridge.bytesConst(wrong))))
    }

    @Test
    fun `commit rejects duplicate attestation index`() {
        val fx = RosenCommitFixture()
        assertFalse(fx.verify(vars = fx.vars() + (3 to SigmaBridge.bytesConst(ByteArray(5)))))
    }

    @Test
    fun `commit rejects extra attestation entries`() {
        val fx = RosenCommitFixture()
        assertFalse(fx.verify(vars = fx.vars() + (3 to SigmaBridge.bytesConst(ByteArray(6) { it.toByte() }))))
    }

    @Test
    fun `commit rejects wrong sequential nonce`() {
        assertFalse(RosenCommitFixture(nonce = 1L).verify())
    }

    @Test
    fun `commit rejects payout equal to vault collateral`() {
        assertFalse(RosenCommitFixture(payoutAmount = 1_000_000L).verify())
    }

    @Test
    fun `commit rejects spending last deal token`() {
        assertFalse(RosenCommitFixture(dealTokens = 1L).verify())
    }

    @Test
    fun `commit rejects invalid AVL proof`() {
        val fx = RosenCommitFixture()
        assertFalse(fx.verify(vars = fx.vars() + (5 to SigmaBridge.bytesConst(ByteArray(32)))))
    }

    @Test
    fun `commit rejects missing source tracker`() {
        val fx = RosenCommitFixture()
        assertFalse(fx.verify(dataInputs = fx.trackers.drop(1)))
    }

    @Test
    fun `commit rejects wrong deal ERG value`() {
        val fx = RosenCommitFixture()
        assertFalse(fx.verify(outputs = fx.outputsWithDeal(fx.dealOut(value = fx.dealErg + 1L))))
    }

    @Test
    fun `commit rejects wrong backup hash`() {
        val fx = RosenCommitFixture()
        assertFalse(fx.verify(outputs = fx.outputsWithDeal(fx.dealOut(backup = ByteArray(32) { 9 }))))
    }

    @Test
    fun `commit accepts shared source and attestation pool`() {
        assertTrue(RosenCommitFixture(attestationWithSource = true).verify())
    }

    @Test
    fun `commit accepts every shared pool combination`() {
        assertTrue(RosenCommitFixture(sourceWithDestination = true).verify())
        assertTrue(RosenCommitFixture(attestationWithDestination = true).verify())
        assertTrue(RosenCommitFixture(sourceWithDestination = true, attestationWithDestination = true).verify())
    }

    @Test
    fun `commit enforces frozen and withdrawal grace states`() {
        assertFalse(RosenCommitFixture(flags = 1L).verify())
        assertFalse(RosenCommitFixture(announcedHeight = 100L).verify())
        assertTrue(RosenCommitFixture(announcedHeight = 280L).verify())
    }

    @Test
    fun `commit rejects non-canonical terms even with valid signatures`() {
        assertFalse(RosenCommitFixture(termsTransform = { terms ->
            terms.copyOf().also { it[0] = 2 }
        }).verify())
        assertFalse(RosenCommitFixture(termsTransform = { terms -> terms + byteArrayOf(0) }).verify())
    }

    @Test
    fun `commit rejects a bad attestation signature`() {
        val fx = RosenCommitFixture()
        val wrong = Schnorr.sign(fx.operators[0].w(), "wrong attestation".toByteArray())
        val signatures = listOf(wrong) + fx.attestationSignatures.drop(1)
        assertFalse(fx.verify(vars = fx.vars() + (4 to bytesCollConst(signatures))))
    }

    @Test
    fun `no-deal merge without dispute returns collateral and ERG`() {
        assertTrue(RosenMergeFixture(action = 2).verify())
    }

    @Test
    fun `no-deal merge consumes source NOT_PAID dispute`() {
        assertTrue(RosenMergeFixture(action = 2, sourceFlag = 1L).verify())
    }

    @Test
    fun `service merge with direct destination attestation`() {
        assertTrue(RosenMergeFixture(action = 3).verify())
    }

    @Test
    fun `merges calculate fees above the former Long multiplication bound`() {
        val payout = 922_337_203_685_478L
        assertTrue(RosenMergeFixture(action = 3, payoutAmount = payout).verify())
        assertTrue(RosenMergeFixture(action = 4, payoutAmount = payout).verify())
    }

    @Test
    fun `merges accept shared pool roles`() {
        assertTrue(RosenMergeFixture(action = 3, sourceWithDestination = true).verify())
        assertTrue(RosenMergeFixture(action = 3, attestationWithDestination = true).verify())
        assertTrue(RosenMergeFixture(
            action = 3, reportForm = 1L,
            sourceWithDestination = true, attestationWithDestination = true,
        ).verify())
        assertTrue(RosenMergeFixture(action = 4, sourceWithDestination = true).verify())
        assertTrue(RosenMergeFixture(
            action = 4, destinationFlag = 2L, attestationWithDestination = true,
        ).verify())
    }

    @Test
    fun `service merge rejects extra direct attestation entries`() {
        val fx = RosenMergeFixture(action = 3)
        assertFalse(fx.verify(vars = fx.vars() + (4 to SigmaBridge.bytesConst(ByteArray(6) { it.toByte() }))))
    }

    @Test
    fun `service dispute does not require direct attestation variables`() {
        val fx = RosenMergeFixture(action = 3, reportForm = 1L)
        assertTrue(fx.verify(vars = fx.vars() - 4 - 5))
    }

    @Test
    fun `service merge consumes destination PAID dispute`() {
        assertTrue(RosenMergeFixture(action = 3, reportForm = 1L).verify())
    }

    @Test
    fun `user payout without destination dispute`() {
        assertTrue(RosenMergeFixture(action = 4).verify())
    }

    @Test
    fun `user payout consumes destination NOT_PAID dispute`() {
        assertTrue(RosenMergeFixture(action = 4, destinationFlag = 2L).verify())
    }

    @Test
    fun `no-deal merge rejects early withdrawal`() {
        assertFalse(RosenMergeFixture(action = 2, commitHeight = 1000L).verify())
    }

    @Test
    fun `user payout rejects early withdrawal`() {
        assertFalse(RosenMergeFixture(action = 4, serviceDeadline = 1000L).verify())
    }

    @Test
    fun `service merge rejects bad fee output`() {
        val fx = RosenMergeFixture(action = 3)
        val outputs = fx.outputs().toMutableList()
        outputs[1] = withTokenAmount(outputs[1], 0, 51L)
        assertFalse(fx.verify(outputs = outputs))
    }

    @Test
    fun `service merge rejects a fee output reused by multiple pool roles`() {
        val fx = RosenMergeFixture(action = 3, sourceWithDestination = true, attestationWithDestination = true)
        val outputs = fx.outputs().toMutableList().also { it.removeAt(2) }
        val reusedSelectors = fx.vars() + mapOf(
            8 to SigmaBridge.byteConst(1),
            9 to SigmaBridge.byteConst(2),
            10 to SigmaBridge.byteConst(3),
        )
        assertFalse(fx.verify(vars = reusedSelectors, outputs = outputs))
    }

    @Test
    fun `user payout rejects a fee output reused by multiple pool roles`() {
        val fx = RosenMergeFixture(action = 4, sourceWithDestination = true, attestationWithDestination = true)
        val outputs = fx.outputs().toMutableList().also { it.removeAt(2) }
        val reusedSelectors = fx.vars() + mapOf(
            3 to SigmaBridge.byteConst(1),
            4 to SigmaBridge.byteConst(2),
            5 to SigmaBridge.byteConst(3),
            6 to SigmaBridge.byteConst(4),
        )
        assertFalse(fx.verify(vars = reusedSelectors, outputs = outputs))
    }

    @Test
    fun `user payout rejects bad backup recipient`() {
        val fx = RosenMergeFixture(action = 4)
        val outputs = fx.outputs().toMutableList()
        val backup = outputs[5]
        outputs[5] = SigmaBridge.candidate(
            backup.value(), outputs[0].ergoTree(), backup.creationHeight(),
            backup.additionalTokens(), backup.additionalRegisters(),
        )
        assertFalse(fx.verify(outputs = outputs))
    }

    @Test
    fun `service merge rejects wrong report form`() {
        assertFalse(RosenMergeFixture(action = 3, reportForm = 2L).verify())
    }

    @Test
    fun `service merge rejects wrong dispute result`() {
        val fx = RosenMergeFixture(action = 3, reportForm = 1L)
        val inputs = fx.inputs().toMutableList()
        inputs[4] = fx.dispute(1L, 2L)
        assertFalse(fx.verify(inputs = inputs))
    }

    @Test
    fun `merge rejects wrong tracker token return`() {
        val fx = RosenMergeFixture(action = 2, sourceFlag = 1L)
        val outputs = fx.outputs().toMutableList()
        outputs[2] = withTokenAmount(outputs[2], 1, 100L)
        assertFalse(fx.verify(outputs = outputs))
    }

    @Test
    fun `deal core rejects modified action recreation`() {
        val fx = RosenMergeFixture(action = 2)
        val original = fx.outputs()
        val action = original.last()

        val wrongScript = original.toMutableList()
        wrongScript[wrongScript.lastIndex] = SigmaBridge.candidate(
            action.value(), original[0].ergoTree(), action.creationHeight(),
            action.additionalTokens(), action.additionalRegisters(),
        )
        assertFalse(fx.verify(outputs = wrongScript))

        val reducedErg = original.toMutableList()
        reducedErg[reducedErg.lastIndex] = SigmaBridge.candidate(
            action.value() - 1L, action.ergoTree(), action.creationHeight(),
            action.additionalTokens(), action.additionalRegisters(),
        )
        assertFalse(fx.verify(outputs = reducedErg))

        val missingNft = original.toMutableList()
        missingNft[missingNft.lastIndex] = withTokenAmount(action, 0, 0L)
        assertFalse(fx.verify(outputs = missingNft))

        val relocated = listOf(original[0], original[0], action)
        assertFalse(fx.verify(outputs = relocated))
    }

    @Test
    fun `merge actions reject malformed action NFT and weakened recreation`() {
        for (action in 2..4) {
            val fx = RosenMergeFixture(action = action)
            assertTrue(fx.verify(), "positive ${ROSEN_DEAL_ACTION_RESOURCES[action]} path")
            fx.verifyActionAuthenticationMutations()
        }
    }

}

private class RosenCommitFixture(
    val nonce: Long = 0L,
    val payoutAmount: Long = 100_000L,
    private val dealTokens: Long = 10L,
    attestationWithSource: Boolean = false,
    sourceWithDestination: Boolean = false,
    attestationWithDestination: Boolean = false,
    private val flags: Long = 0L,
    private val announcedHeight: Long = 0L,
    private val termsTransform: (ByteArray) -> ByteArray = { it },
) {
    val owner: DLogProtocol.DLogProverInput = DLogProtocol.DLogProverInput(BigInteger.ONE)
    val operators = List(8) { DLogProtocol.DLogProverInput(BigInteger.valueOf(it + 2L)) }
    private val driver = RosenContractFixture(activatedVersion = 3)
    private val trackerTree = driver.p2pkTree

    private val vaultId = ByteArray(32) { 1 }
    private val sourcePoolId = ByteArray(32) { 2 }
    private val destinationPoolId = if (sourceWithDestination) sourcePoolId else ByteArray(32) { 3 }
    private val attestationPoolId = when {
        attestationWithSource -> sourcePoolId
        attestationWithDestination -> destinationPoolId
        else -> ByteArray(32) { 4 }
    }
    private val collateralTokenId = ByteArray(32) { 5 }
    private val dealTokenId = ByteArray(32) { 6 }
    private val backupHash = ByteArray(32) { 7 }
    private val uiHash = ByteArray(32) { 8 }

    private val avlHelper = SigmaBridge.avlEmptyInsertOnly()
    private val avl = avlHelper.tree()

    private val terms = termsTransform(dealTerms(nonce, payoutAmount))
    private val dealId = SigmaBridge.blake2b256(DEAL_DOMAIN, terms)
    private val proof = avlHelper.insert(u64be(nonce + 1L), dealId).let {
        avlHelper.proof()
    }
    private val insertedTree = avl.updateDigest(SigmaBridge.collFrom(avlHelper.digest()))

    val serviceSignature = Schnorr.sign(owner.w(), SERVICE_DOMAIN + terms)
    val attestationMessage = ATTEST_DOMAIN + attestationPoolId + dealId
    val attestationSignatures = operators.take(5).map { Schnorr.sign(it.w(), attestationMessage) }

    private val trackerScriptHash = SigmaBridge.blake2b256(trackerTree.bytes())
    val vaultTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(trackerScriptHash),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(trackerScriptHash),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(trackerScriptHash),
        "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000L),
        "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
        "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
        "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720L),
        "UI_FEE_BPS" to ConstValue.LongNum(5L),
        "UI_RECIPIENT_HASH" to ConstValue.Bytes(ByteArray(32) { 8 }),
    ))
    val dealErg = 1_000_000L + 2_000_000L + 5_000_000L

    private val vaultBox = SigmaBridge.box(
        20_000_000L,
        vaultTree,
        SigmaBridge.tokens(listOf(t(vaultId, 1L), t(collateralTokenId, 1_000_000L), t(dealTokenId, dealTokens))),
        SigmaBridge.regs(listOf(
            reg(4, SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(owner)))),
            reg(5, SigmaBridge.avlConst(avl)),
            reg(6, SigmaBridge.longConst(-1L)),
            reg(7, SigmaBridge.longConst(announcedHeight)),
            reg(8, longsConst(0L, flags)),
            reg(9, SigmaBridge.bytesConst(attestationPoolId)),
        )),
        "ab".repeat(32), 0, 1000,
    )

    val trackers: List<ErgoBox> = listOf(sourcePoolId, destinationPoolId, attestationPoolId).distinct().map { poolId ->
        SigmaBridge.box(
            1_000_000L,
            trackerTree,
            SigmaBridge.tokens(listOf(t(poolId, 1L))),
            SigmaBridge.regs(listOf(
                reg(4, bytesCollConst(operators.map { SigmaBridge.ecpEncoded(SigmaBridge.ecp(it), true) })),
                reg(5, SigmaBridge.avlConst(avl)),
                reg(6, longsConst(8L, 5L, 180L, 50_000L, 500_000_000_000L)),
                reg(7, SigmaBridge.bytesConst(ByteArray(32) { 11 })),
                reg(8, SigmaBridge.bytesConst(ByteArray(32) { 12 })),
                reg(9, bytesCollConst(listOf(ByteArray(32) { 13 }, ByteArray(32) { 14 }))),
            )),
            java.util.HexFormat.of().formatHex(poolId), 0, 1000,
        )
    }

    private fun vaultOut() = SigmaBridge.candidate(
        20_000_000L - dealErg,
        vaultTree,
        1000,
        SigmaBridge.tokens(listOf(
            t(vaultId, 1L),
            t(collateralTokenId, 1_000_000L - payoutAmount),
            t(dealTokenId, dealTokens - 1L),
        )),
        SigmaBridge.regs(listOf(
            reg(4, SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(owner)))),
            reg(5, SigmaBridge.avlConst(insertedTree)),
            reg(6, SigmaBridge.longConst(nonce)),
            reg(7, SigmaBridge.longConst(announcedHeight)),
            reg(8, longsConst(payoutAmount, flags)),
            reg(9, SigmaBridge.bytesConst(attestationPoolId)),
        )),
    )

    fun dealOut(value: Long = dealErg, backup: ByteArray = backupHash) = SigmaBridge.candidate(
        value,
        trackerTree,
        1000,
        SigmaBridge.tokens(listOf(t(dealTokenId, 1L), t(collateralTokenId, payoutAmount))),
        SigmaBridge.regs(listOf(
            reg(4, SigmaBridge.bytesConst(dealId)),
            reg(5, SigmaBridge.bytesConst(backup)),
            reg(6, bytesCollConst(listOf(vaultId, sourcePoolId, destinationPoolId, attestationPoolId, uiHash))),
            reg(7, longsConst(nonce, payoutAmount, 1000L, 0L, 0L, 2_000_000L, 0L)),
            reg(8, SigmaBridge.bytesConst(ByteArray(0))),
        )),
    )

    fun outputsWithDeal(deal: ErgoBoxCandidate) = listOf(vaultOut(), deal)

    fun termsForSigning(): ByteArray = terms

    fun vars(): Map<Int, EvaluatedValue<out SType>> = mapOf(
        0 to SigmaBridge.byteConst(0),
        1 to SigmaBridge.bytesConst(terms),
        2 to SigmaBridge.bytesConst(serviceSignature),
        3 to SigmaBridge.bytesConst(ByteArray(5) { it.toByte() }),
        4 to bytesCollConst(attestationSignatures),
        5 to SigmaBridge.bytesConst(proof),
        7 to SigmaBridge.byteConst(1),
    )

    fun verify(
        vars: Map<Int, EvaluatedValue<out SType>> = vars(),
        outputs: List<ErgoBoxCandidate> = outputsWithDeal(dealOut()),
        dataInputs: List<ErgoBox> = trackers,
    ): Boolean = driver.verifySpend(
        vaultTree,
        vaultBox,
        inputs = listOf(vaultBox),
        dataInputs = dataInputs,
        outputs = outputs,
        height = 1000,
        vars = vars,
    )

    private fun dealTerms(nonce: Long, payout: Long): ByteArray {
        val out = ByteArrayOutputStream()
        fun i16(value: Int) = out.write(ByteBuffer.allocate(2).putShort(value.toShort()).array())
        fun i32(value: Long) = out.write(ByteBuffer.allocate(4).putInt(value.toInt()).array())
        fun writeLong(value: Long) = out.write(ByteBuffer.allocate(8).putLong(value).array())
        fun bytes(value: ByteArray) = out.write(value)
        fun variable(value: ByteArray) {
            i16(value.size)
            bytes(value)
        }

        out.write(1)
        bytes(vaultId)
        writeLong(nonce)
        i32(1L)
        bytes(ByteArray(32) { 21 })
        variable("bc1q-source".toByteArray())
        variable("xmr-service-deposit".toByteArray())
        bytes(backupHash)
        writeLong(100_000L)
        i32(2L)
        bytes(ByteArray(32) { 22 })
        variable("xmr-receiver".toByteArray())
        writeLong(95_000L)
        writeLong(1_700_000_000L)
        bytes(sourcePoolId)
        bytes(destinationPoolId)
        writeLong(payout)
        writeLong(2_000_000L)
        return out.toByteArray()
    }
}

private class RosenWithdrawalFixture(
    announcedHeight: Long = 0L,
    private val outstanding: Long = 0L,
    private val dealTokens: Long = 10L,
    private val flags: Long = 0L,
    private val newAnnouncedHeight: Long = 1000L,
) {
    val driver = RosenContractFixture(activatedVersion = 3)
    private val owner = DLogProtocol.DLogProverInput(BigInteger.ONE)
    val otherOwner: DLogProtocol.DLogProverInput = DLogProtocol.DLogProverInput(BigInteger.TWO)
    private val vaultId = ByteArray(32) { 1 }
    private val collateralTokenId = ByteArray(32) { 5 }
    private val dealTokenId = ByteArray(32) { 6 }
    private val attestationPoolId = ByteArray(32) { 4 }
    private val avl = SigmaBridge.avlEmptyInsertOnly().tree()
    private val scriptHash = SigmaBridge.blake2b256(driver.p2pkTree.bytes())
    private val vaultTree = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(scriptHash),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(scriptHash),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(scriptHash),
        "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000L),
        "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
        "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
        "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720L),
        "UI_FEE_BPS" to ConstValue.LongNum(5L),
        "UI_RECIPIENT_HASH" to ConstValue.Bytes(scriptHash),
    ))
    private val tokens = SigmaBridge.tokens(listOf(
        t(vaultId, 1L), t(collateralTokenId, 1_000_000L), t(dealTokenId, dealTokens),
    ))
    private val vaultBox = SigmaBridge.box(
        20_000_000L,
        vaultTree,
        tokens,
        SigmaBridge.regs(listOf(
            reg(4, SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(owner)))),
            reg(5, SigmaBridge.avlConst(avl)),
            reg(6, SigmaBridge.longConst(-1L)),
            reg(7, SigmaBridge.longConst(announcedHeight)),
            reg(8, longsConst(outstanding, flags)),
            reg(9, SigmaBridge.bytesConst(attestationPoolId)),
        )),
        "ab".repeat(32), 0, 1000,
    )

    fun announcementOutput(
        announcementHeight: Long = newAnnouncedHeight,
        register: Pair<Int, EvaluatedValue<out SType>>? = null,
    ): ErgoBoxCandidate {
        val registers = mutableMapOf<Int, EvaluatedValue<out SType>>(
            4 to SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(owner))),
            5 to SigmaBridge.avlConst(avl),
            6 to SigmaBridge.longConst(-1L),
            7 to SigmaBridge.longConst(announcementHeight),
            8 to longsConst(outstanding, flags),
            9 to SigmaBridge.bytesConst(attestationPoolId),
        )
        if (register != null) registers[register.first] = register.second
        return SigmaBridge.candidate(
            20_000_000L, vaultTree, 1000, tokens,
            SigmaBridge.regs(registers.map { reg(it.key, it.value) }),
        )
    }

    fun verifyAnnouncement(
        outputs: List<ErgoBoxCandidate> = listOf(announcementOutput()),
        secrets: List<sigmastate.crypto.SigmaProtocolPrivateInput<*>> = listOf(owner),
    ): Boolean = driver.verifySpend(
        vaultTree, vaultBox, listOf(vaultBox), outputs = outputs, height = 1000,
        vars = mapOf(0 to SigmaBridge.byteConst(60)), secrets = secrets,
    )

    fun verifyCompletion(
        height: Int = 6041,
        secrets: List<sigmastate.crypto.SigmaProtocolPrivateInput<*>> = listOf(owner),
    ): Boolean {
        val drain = SigmaBridge.candidate(1L, driver.p2pkTree, height, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs())
        return driver.verifySpend(
            vaultTree, vaultBox, listOf(vaultBox), outputs = listOf(drain), height = height,
            vars = mapOf(0 to SigmaBridge.byteConst(70)), secrets = secrets,
        )
    }
}

private object Schnorr {
    private val curve = SECNamedCurves.getByName("secp256k1")
    private val order = curve.n

    fun sign(secret: BigInteger, message: ByteArray, requireHigh: Boolean = false): ByteArray {
        val publicKey = curve.g.multiply(secret).normalize().getEncoded(true)
        var k = BigInteger.ONE
        while (true) {
            val r = curve.g.multiply(k).normalize().getEncoded(true)
            val e = BigInteger(1, SigmaBridge.blake2b256(r, message, publicKey)).mod(order)
            val z = k.add(e.multiply(secret)).mod(order)
            if (z.signum() > 0 && (!requireHigh || z.bitLength() == 256)) {
                return r + unsigned32(z)
            }
            k = k.add(BigInteger.ONE)
        }
        error("unreachable")
    }

    private fun unsigned32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val payload = if (raw.size > 1 && raw[0] == 0.toByte()) raw.drop(1) else raw.toList()
        check(payload.size <= 32)
        return ByteArray(32 - payload.size) + payload.toByteArray()
    }
}

private fun u64be(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

private fun longsConst(vararg values: Long) = SigmaBridge.longCollConst(values.toList())

private fun bytesCollConst(values: List<ByteArray>) = SigmaBridge.bytesCollConst(values)

private fun fee(amount: Long, bps: Long): Long = BigInteger.valueOf(amount)
    .multiply(BigInteger.valueOf(bps))
    .divide(BigInteger.valueOf(10000L))
    .longValueExact()

private val DEAL_DOMAIN = "RID1".toByteArray()
private val SERVICE_DOMAIN = "RIS1".toByteArray()
private val ATTEST_DOMAIN = "RIA1".toByteArray()


private class RosenMergeFixture(
    private val action: Int,
    private val sourceFlag: Long = 0L,
    private val destinationFlag: Long = 0L,
    private val reportForm: Long = 0L,
    private val commitHeight: Long = 600L,
    private val serviceDeadline: Long = 900L,
    private val sourceWithDestination: Boolean = false,
    private val attestationWithSource: Boolean = false,
    private val attestationWithDestination: Boolean = false,
    private val payoutAmount: Long = 100_000L,
) {
    private val driver = RosenContractFixture(activatedVersion = 3)
    private val owner = DLogProtocol.DLogProverInput(BigInteger.ONE)
    private val operators = List(8) { DLogProtocol.DLogProverInput(BigInteger.valueOf(it + 2L)) }
    private val vaultId = ByteArray(32) { 1 }
    private val sourcePoolId = ByteArray(32) { 2 }
    private val destinationPoolId = if (sourceWithDestination) sourcePoolId else ByteArray(32) { 3 }
    private val attestationPoolId = when {
        attestationWithSource -> sourcePoolId
        attestationWithDestination -> destinationPoolId
        else -> ByteArray(32) { 4 }
    }
    private val collateralTokenId = ByteArray(32) { 5 }
    private val dealTokenId = ByteArray(32) { 6 }
    private val disputeTokenId = ByteArray(32) { 14 }
    private val operatorTokenId = ByteArray(32) { 13 }
    private val originDealBoxId = ByteArray(32) { 42 }
    private val nonce = 0L
    private val collateralAmount = payoutAmount * 10L
    private val reportHeight = 990L
    private val eventDigest = ByteArray(32) { 22 }
    private val backupHash = SigmaBridge.blake2b256(driver.p2pkTree.bytes())
    private val uiHash = SigmaBridge.blake2b256(driver.p2pkTree.bytes())
    private val avl = SigmaBridge.avlEmptyInsertOnly().tree()
    private val actionNftIds = (0..4).map { action -> ByteArray(32) { (20 + action).toByte() } }
    private val actionNftId = actionNftIds[action]
    private val actionNftConstants = mapOf(
        "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(actionNftIds[0]),
        "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(actionNftIds[1]),
        "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNftIds[2]),
        "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNftIds[3]),
        "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(actionNftIds[4]),
    )
    val dealTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_deal.es", actionNftConstants)
    private val disputeTree = ContractCompiler.compileResourceV6("rosen_dispute.es", actionNftConstants)
    private val permitTree = ContractCompiler.compileResourceV6("rosen_permit.es", mapOf(
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(disputeTree.bytes())),
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 26 }),
    ))
    private val poolTree = ContractCompiler.compileResourceV6("rosen_pool.es", actionNftConstants + mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dealTree.bytes())),
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(disputeTree.bytes())),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 25 }),
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 26 }),
    ))
    private val trackerScriptHash = SigmaBridge.blake2b256(poolTree.bytes())
    private val disputeScriptHash = SigmaBridge.blake2b256(disputeTree.bytes())
    val actionTree: ErgoTree = ContractCompiler.compileResourceV6(ROSEN_DEAL_ACTION_RESOURCES[action], mapOf(
        ROSEN_DEAL_ACTION_NFT_CONSTANTS[action] to ConstValue.Bytes(actionNftId),
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dealTree.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(disputeScriptHash),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(trackerScriptHash),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
        "UI_FEE_BPS" to ConstValue.LongNum(5L),
    ))
    private val vaultTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dealTree.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(disputeScriptHash),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(trackerScriptHash),
        "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000L),
        "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
        "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
        "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720L),
        "UI_FEE_BPS" to ConstValue.LongNum(5L),
        "UI_RECIPIENT_HASH" to ConstValue.Bytes(uiHash),
    ))
    private val dealId = SigmaBridge.blake2b256("deal".toByteArray())

    private fun token(id: ByteArray, amount: Long) = t(id, amount)

    private val vaultBox = SigmaBridge.box(
        20_000_000L,
        vaultTree,
        SigmaBridge.tokens(listOf(token(vaultId, 1L), token(collateralTokenId, collateralAmount), token(dealTokenId, 10L))),
        SigmaBridge.regs(listOf(
            reg(4, SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(owner)))),
            reg(5, SigmaBridge.avlConst(avl)),
            reg(6, SigmaBridge.longConst(0L)),
            reg(7, SigmaBridge.longConst(0L)),
            reg(8, longsConst(payoutAmount, 0L)),
            reg(9, SigmaBridge.bytesConst(attestationPoolId)),
        )),
        "a0".repeat(32), 0, 1000,
    )

    private val actionBox = SigmaBridge.box(
        1_000_000L,
        actionTree,
        SigmaBridge.tokens(listOf(token(actionNftId, 1L))),
        SigmaBridge.emptyRegs(),
        "a2".repeat(32), 0, 1000,
    )

    private fun tracker(poolId: ByteArray): ErgoBox = SigmaBridge.box(
        1_000_000L,
        poolTree,
        SigmaBridge.tokens(listOf(token(poolId, 1L), token(disputeTokenId, 100L), token(operatorTokenId, 8L))),
        SigmaBridge.regs(listOf(
            reg(4, bytesCollConst(operators.map { SigmaBridge.ecpEncoded(SigmaBridge.ecp(it), true) })),
            reg(5, SigmaBridge.avlConst(avl)),
            reg(6, longsConst(8L, 5L, 180L, 50_000L, 500_000_000_000L)),
            reg(7, SigmaBridge.bytesConst(SigmaBridge.blake2b256(driver.p2pkTree.bytes()))),
            reg(8, SigmaBridge.bytesConst(ByteArray(32) { 12 })),
            reg(9, bytesCollConst(listOf(operatorTokenId, disputeTokenId))),
        )),
        java.util.HexFormat.of().formatHex(poolId), 0, 1000,
    )

    private val sourceTracker = tracker(sourcePoolId)
    private val destinationTracker = tracker(destinationPoolId)
    private val attestationTracker = tracker(attestationPoolId)

    private fun deal(): ErgoBox = SigmaBridge.box(
        8_000_000L,
        dealTree,
        SigmaBridge.tokens(listOf(token(dealTokenId, 1L), token(collateralTokenId, payoutAmount))),
        SigmaBridge.regs(listOf(
            reg(4, SigmaBridge.bytesConst(dealId)),
            reg(5, SigmaBridge.bytesConst(backupHash)),
            reg(6, bytesCollConst(listOf(vaultId, sourcePoolId, destinationPoolId, attestationPoolId, uiHash))),
            reg(7, longsConst(nonce, payoutAmount, commitHeight, if (action == 2) 0L else 1L, serviceDeadline, 2_000_000L, sourceFlag + destinationFlag)),
            reg(8, SigmaBridge.bytesConst(originDealBoxId)),
        )),
        "a1".repeat(32), 0, 1000,
    )

    fun dispute(kind: Long, result: Long): ErgoBox {
        val poolId = if (kind == 0L) sourcePoolId else destinationPoolId
        return SigmaBridge.box(
            1_000_000L,
            disputeTree,
            SigmaBridge.tokens(listOf(token(disputeTokenId, 1L))),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.bytesConst(originDealBoxId)),
                reg(5, SigmaBridge.bytesConst(vaultId + u64be(nonce))),
                reg(6, longsConst(800L, 900L, kind, result, reportHeight)),
                reg(7, bytesCollConst(listOf(poolId, dealId))),
                reg(8, bytesCollConst(List(8) { ByteArray(0) })),
                reg(9, if (result == 1L) SigmaBridge.bytesConst(eventDigest) else SigmaBridge.bytesConst(ByteArray(0))),
            )),
            (if (kind == 0L) "d0" else "d1").repeat(32), 0, 1000,
        )
    }

    private fun vaultOut(): ErgoBoxCandidate {
        val collateralDelta = when (action) {
            2 -> payoutAmount
            3 -> payoutAmount - 4L * fee(payoutAmount, 5L)
            else -> 0L
        }
        val ergDelta = when (action) {
            2 -> 8_000_000L
            3 -> 8_000_000L - 4_000_000L
            else -> 8_000_000L - 5_000_000L
        }
        return SigmaBridge.candidate(
            20_000_000L + ergDelta,
            vaultTree,
            1000,
            SigmaBridge.tokens(listOf(
                token(vaultId, 1L),
                token(collateralTokenId, collateralAmount + collateralDelta),
                token(dealTokenId, 11L),
            )),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(owner)))),
                reg(5, SigmaBridge.avlConst(avl)),
                reg(6, SigmaBridge.longConst(0L)),
                reg(7, SigmaBridge.longConst(0L)),
                reg(8, longsConst(0L, 0L)),
                reg(9, SigmaBridge.bytesConst(attestationPoolId)),
            )),
        )
    }

    private fun trackerOut(tracker: ErgoBox, dispute: ErgoBox): ErgoBoxCandidate {
        val tokens = tracker.additionalTokens()
        val disputeBalance = tokens.apply(1)._2() as Long
        return SigmaBridge.candidate(
            tracker.value() + dispute.value(),
            poolTree,
            1000,
            tokens.updated(1, t(tokens.apply(1)._1(), disputeBalance + 1L)),
            SigmaBridge.regs((4..9).map { id ->
                reg(id, tracker.additionalRegisters().apply(SigmaBridge.regId(id)))
            }),
        )
    }

    private fun feeOut(amount: Long): ErgoBoxCandidate = SigmaBridge.candidate(
        1_000_000L,
        driver.p2pkTree,
        1000,
        SigmaBridge.tokens(listOf(token(collateralTokenId, amount))),
        SigmaBridge.emptyRegs(),
    )

    private fun backupOut(): ErgoBoxCandidate = feeOut(
        payoutAmount - 2L * fee(payoutAmount, 20L) - fee(payoutAmount, 5L) - fee(payoutAmount, 10L),
    )

    private fun actionOut(): ErgoBoxCandidate = SigmaBridge.candidate(
        1_000_000L,
        actionTree,
        1000,
        SigmaBridge.tokens(listOf(token(actionNftId, 1L))),
        SigmaBridge.emptyRegs(),
    )

    fun outputs(): List<ErgoBoxCandidate> {
        val base = when (action) {
            2 -> listOf(vaultOut(), actionOut()) + if (sourceFlag == 1L) {
                listOf(trackerOut(sourceTracker, dispute(0L, 2L)))
            } else {
                emptyList()
            }
            3 -> listOf(
                vaultOut(),
                feeOut(fee(payoutAmount, 5L)),
                feeOut(fee(payoutAmount, 5L)),
                feeOut(fee(payoutAmount, 5L)),
                feeOut(fee(payoutAmount, 5L)),
                actionOut(),
            ) + if (reportForm == 1L) listOf(trackerOut(destinationTracker, dispute(1L, 1L))) else emptyList()
            else -> listOf(
                vaultOut(),
                feeOut(fee(payoutAmount, 20L)),
                feeOut(fee(payoutAmount, 20L)),
                feeOut(fee(payoutAmount, 5L)),
                feeOut(fee(payoutAmount, 10L)),
                backupOut(),
                actionOut(),
            ) + if (destinationFlag == 2L) listOf(trackerOut(destinationTracker, dispute(1L, 2L))) else emptyList()
        }
        return base
    }

    fun inputs(): List<ErgoBox> = when (action) {
        2 -> if (sourceFlag == 1L) listOf(vaultBox, deal(), actionBox, sourceTracker, dispute(0L, 2L)) else listOf(vaultBox, deal(), actionBox)
        3 -> if (reportForm == 1L) listOf(vaultBox, deal(), actionBox, destinationTracker, dispute(1L, 1L)) else listOf(vaultBox, deal(), actionBox)
        else -> if (destinationFlag == 2L) listOf(vaultBox, deal(), actionBox, destinationTracker, dispute(1L, 2L)) else listOf(vaultBox, deal(), actionBox)
    }

    private fun dataInputs(): List<ErgoBox> = when (action) {
        2 -> emptyList()
        3 -> if (reportForm == 1L) {
            listOf(sourceTracker, attestationTracker).distinct()
        } else {
            listOf(sourceTracker, destinationTracker, attestationTracker).distinct()
        }
        else -> if (destinationFlag == 2L) {
            listOf(sourceTracker, attestationTracker).distinct()
        } else {
            listOf(sourceTracker, destinationTracker, attestationTracker).distinct()
        }
    }

    private fun paymentMessage(): ByteArray = PAYMENT_DOMAIN + destinationPoolId + dealId + byteArrayOf(1) + eventDigest + u64be(reportHeight)

    fun vars(): Map<Int, EvaluatedValue<out SType>> = when (action) {
        2 -> mapOf(
            0 to SigmaBridge.byteConst(action * 10),
            1 to SigmaBridge.byteConst(0),
        )
        3 -> mapOf(
            0 to SigmaBridge.byteConst(action * 10),
            1 to SigmaBridge.byteConst(reportForm.toInt()),
            2 to SigmaBridge.bytesConst(eventDigest),
            3 to SigmaBridge.longConst(reportHeight),
            4 to SigmaBridge.bytesConst(ByteArray(5) { it.toByte() }),
            5 to bytesCollConst(operators.take(5).map { Schnorr.sign(it.w(), paymentMessage()) }),
            6 to SigmaBridge.byteConst(0),
            7 to SigmaBridge.byteConst(1),
            8 to SigmaBridge.byteConst(2),
            9 to SigmaBridge.byteConst(3),
            10 to SigmaBridge.byteConst(4),
        )
        else -> mapOf(
            0 to SigmaBridge.byteConst(action * 10),
            1 to SigmaBridge.byteConst(0),
            2 to SigmaBridge.byteConst(1),
            3 to SigmaBridge.byteConst(2),
            4 to SigmaBridge.byteConst(3),
            5 to SigmaBridge.byteConst(4),
            6 to SigmaBridge.byteConst(5),
        )
    }

    fun verifyActionAuthenticationMutations() = assertDealActionAuthenticationRejected(
        inputs(), dataInputs(), outputs(),
    ) { self, mutatedInputs, mutatedOutputs ->
        driver.verifySpend(
            actionTree, self, mutatedInputs, dataInputs(), mutatedOutputs, 1000,
            vars = vars() + (0 to SigmaBridge.byteConst(action * 10 + if (action == 2) 1 else mutatedOutputs.size - 1)),
        )
    }

    fun verify(
        vars: Map<Int, EvaluatedValue<out SType>> = vars(),
        outputs: List<ErgoBoxCandidate> = outputs(),
        inputs: List<ErgoBox> = inputs(),
        dataInputs: List<ErgoBox> = dataInputs(),
    ): Boolean {
        val actionOutputIndex = when (action) {
            2 -> 1
            3 -> 5
            4 -> 6
            else -> outputs.size - 1
        }
        val actionSelector = action * 10 + actionOutputIndex
        val vaultOk = driver.verifySpend(
            vaultTree,
            inputs[0],
            inputs = inputs,
            dataInputs = dataInputs,
            outputs = outputs,
            height = 1000,
            vars = mapOf(0 to SigmaBridge.byteConst(actionSelector)),
        )
        val dealOk = driver.verifySpend(
            dealTree,
            inputs[1],
            inputs = inputs,
            dataInputs = dataInputs,
            outputs = outputs,
            height = 1000,
            vars = mapOf(0 to SigmaBridge.byteConst(actionSelector)),
        )
        val actionOk = driver.verifySpend(
            actionTree,
            inputs[2],
            inputs = inputs,
            dataInputs = dataInputs,
            outputs = outputs,
            height = 1000,
            vars = vars + (0 to SigmaBridge.byteConst(actionSelector)),
        )
        val trackerOutputIndex = when {
            action == 2 && sourceFlag == 1L -> 2
            action == 3 && reportForm == 1L -> 6
            action == 4 && destinationFlag == 2L -> 7
            else -> null
        }
        val poolOk = trackerOutputIndex == null || driver.verifySpend(
            poolTree,
            inputs[3],
            inputs = inputs,
            dataInputs = dataInputs,
            outputs = outputs,
            height = 1000,
            vars = mapOf(0 to SigmaBridge.byteConst(20 + actionOutputIndex), 1 to SigmaBridge.byteConst(trackerOutputIndex)),
        )
        val disputeOk = trackerOutputIndex == null || driver.verifySpend(
            disputeTree,
            inputs[4],
            inputs = inputs,
            dataInputs = dataInputs,
            outputs = outputs,
            height = 1000,
            vars = mapOf(0 to SigmaBridge.byteConst(30), 1 to SigmaBridge.byteConst(trackerOutputIndex)),
        )
        return vaultOk && dealOk && actionOk && poolOk && disputeOk
    }
}

private val PAYMENT_DOMAIN = "RIP1".toByteArray()

package p2pgate.rosen.offchain

import java.math.BigInteger
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertTrue
import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.SigmaBridge
import scala.Tuple2
import sigma.ast.EvaluatedValue
import sigma.ast.SType

class RosenContractCompatibilitySpec {
    @Test
    fun `production terms and signatures pass Rosen vault Commit`() {
        val owner = BigInteger.ONE
        val operators = List(8) { BigInteger.valueOf(it + 2L) }
        val driver = RosenOffchainFixture(activatedVersion = 3)
        val trackerTree = driver.p2pkTree
        val vaultId = ByteArray(32) { 1 }
        val poolId = ByteArray(32) { 2 }
        val collateralId = ByteArray(32) { 5 }
        val dealTokenId = ByteArray(32) { 6 }
        val backupHash = ByteArray(32) { 7 }
        val uiHash = ByteArray(32) { 8 }
        val avlHelper = SigmaBridge.avlEmptyInsertOnly()
        val avl = avlHelper.tree()
        val terms = RosenDealTerms(
            vaultId, 0, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, backupHash,
            100_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 1_700_000_000,
            poolId, poolId, 10_000, 2_000_000,
        )
        val encoded = terms.encode()
        val proof = avlHelper.insert(ByteBuffer.allocate(8).putLong(1).array(), terms.dealId).let { avlHelper.proof() }
        val inserted = avl.updateDigest(SigmaBridge.collFrom(avlHelper.digest()))
        val vaultTree = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(trackerTree.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(trackerTree.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(trackerTree.bytes())),
            "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
            "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000L),
            "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
            "WITHDRAWAL_DELAY" to ConstValue.Raw("5040L"),
            "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720L),
            "UI_FEE_BPS" to ConstValue.LongNum(5L),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
            "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
            "UI_RECIPIENT_HASH" to ConstValue.Bytes(uiHash),
        ) + RosenTiming.DEFAULT.compilerConstants())
        val vaultBox = SigmaBridge.box(
            20_000_000L, vaultTree,
            SigmaBridge.tokens(listOf(t(vaultId, 1), t(collateralId, 1_000_000), t(dealTokenId, 100))),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(dlog(owner))))),
                reg(5, SigmaBridge.avlConst(avl)), reg(6, SigmaBridge.longConst(-1)), reg(7, SigmaBridge.longConst(0)),
                reg(8, SigmaBridge.longCollConst(listOf(0, 0))), reg(9, SigmaBridge.bytesConst(poolId)),
            )), "ab".repeat(32), 0, 1000,
        )
        val tracker = SigmaBridge.box(
            1_000_000L, trackerTree, SigmaBridge.tokens(listOf(t(poolId, 1))),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.bytesCollConst(operators.map { RosenSchnorr.publicKey(it) })),
                reg(5, SigmaBridge.avlConst(avl)), reg(6, SigmaBridge.longCollConst(listOf(8, 5, 180, 50_000, 500_000_000_000))),
                reg(7, SigmaBridge.bytesConst(ByteArray(32) { 11 })), reg(8, SigmaBridge.bytesConst(ByteArray(32) { 12 })),
                reg(9, SigmaBridge.bytesCollConst(listOf(ByteArray(32) { 13 }, ByteArray(32) { 14 }))),
            )), "cd".repeat(32), 0, 1000,
        )
        val vaultOut = SigmaBridge.candidate(
            12_000_000L, vaultTree, 1000,
            SigmaBridge.tokens(listOf(t(vaultId, 1), t(collateralId, 990_000), t(dealTokenId, 99))),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(dlog(owner))))),
                reg(5, SigmaBridge.avlConst(inserted)), reg(6, SigmaBridge.longConst(0)), reg(7, SigmaBridge.longConst(0)),
                reg(8, SigmaBridge.longCollConst(listOf(10_000, 0))), reg(9, SigmaBridge.bytesConst(poolId)),
            )),
        )
        val dealOut = SigmaBridge.candidate(
            8_000_000L, trackerTree, 1000,
            SigmaBridge.tokens(listOf(t(dealTokenId, 1), t(collateralId, 10_000))),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.bytesConst(terms.dealId)), reg(5, SigmaBridge.bytesConst(backupHash)),
                reg(6, SigmaBridge.bytesCollConst(listOf(vaultId, poolId, poolId, poolId, uiHash))),
                reg(7, SigmaBridge.longCollConst(listOf(0, 10_000, 1000, 0, 0, 2_000_000, 0))), reg(8, SigmaBridge.bytesConst(ByteArray(0))),
            )),
        )
        val attestationMessage = RosenProtocol.preDealMessage(poolId, terms.dealId)
        val vars = mapOf(
            0 to SigmaBridge.byteConst(0), 1 to SigmaBridge.bytesConst(encoded),
            2 to SigmaBridge.bytesConst(RosenSchnorr.sign(owner, RosenProtocol.serviceMessage(encoded))),
            3 to SigmaBridge.bytesConst(ByteArray(5) { it.toByte() }),
            4 to SigmaBridge.bytesCollConst(operators.take(5).map { RosenSchnorr.sign(it, attestationMessage) }),
            5 to SigmaBridge.bytesConst(proof), 7 to SigmaBridge.byteConst(1),
        )
        assertTrue(driver.verifySpend(vaultTree, vaultBox, listOf(vaultBox), listOf(tracker), listOf(vaultOut, dealOut), 1000, vars = vars))
    }

    @Test
    fun `production payment signatures pass SourceReport contract`() {
        val driver = RosenOffchainFixture(activatedVersion = 3)
        val tree = driver.p2pkTree
        val operators = List(8) { BigInteger.valueOf(it + 1L) }
        val poolId = ByteArray(32) { 2 }
        val dealId = ByteArray(32) { 42 }
        val digest = ByteArray(32) { 9 }
        val actionNft = ByteArray(32) { 20 }
        val actionTree = ContractCompiler.compileResourceV6("rosen_deal_source_report.es", mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(tree.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(tree.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(tree.bytes())),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L), "UI_FEE_BPS" to ConstValue.LongNum(5L),
        ) + RosenTiming.DEFAULT.compilerConstants())
        val avl = SigmaBridge.avlEmptyInsertOnly().tree()
        val tracker = SigmaBridge.box(
            1_000_000L, tree, SigmaBridge.tokens(listOf(t(poolId, 1))),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.bytesCollConst(operators.map { RosenSchnorr.publicKey(it) })), reg(5, SigmaBridge.avlConst(avl)),
                reg(6, SigmaBridge.longCollConst(listOf(8, 5, 180, 50_000, 500_000_000_000))),
            )), "cd".repeat(32), 0, 1000,
        )
        val deal = SigmaBridge.box(
            8_000_000L, tree, SigmaBridge.tokens(listOf(t(ByteArray(32) { 6 }, 1), t(ByteArray(32) { 5 }, 100_000))),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.bytesConst(dealId)), reg(5, SigmaBridge.bytesConst(ByteArray(32) { 7 })),
                reg(6, SigmaBridge.bytesCollConst(listOf(ByteArray(32) { 1 }, poolId, ByteArray(32) { 3 }, ByteArray(32) { 4 }, ByteArray(32) { 8 }))),
                reg(7, SigmaBridge.longCollConst(listOf(0, 100_000, 800, 0, 0, 2_000_000, 0))), reg(8, SigmaBridge.bytesConst(ByteArray(0))),
            )), "c9".repeat(32), 0, 1000,
        )
        val action = SigmaBridge.box(1_000_000L, actionTree, SigmaBridge.tokens(listOf(t(actionNft, 1))), SigmaBridge.emptyRegs(), "c0".repeat(32), 0, 1000)
        val dealOut = SigmaBridge.candidate(
            deal.value(), tree, 1000, deal.additionalTokens(),
            SigmaBridge.regs(listOf(
                reg(4, SigmaBridge.bytesConst(dealId)), reg(5, SigmaBridge.bytesConst(ByteArray(32) { 7 })),
                reg(6, deal.additionalRegisters().apply(SigmaBridge.regId(6))),
                reg(7, SigmaBridge.longCollConst(listOf(0, 100_000, 800, 1, 1170, 2_000_000, 0))), reg(8, SigmaBridge.bytesConst(ByteArray(0))),
            )),
        )
        val actionOut = SigmaBridge.candidate(1_000_000L, actionTree, 1000, SigmaBridge.tokens(listOf(t(actionNft, 1))), SigmaBridge.emptyRegs())
        val message = RosenProtocol.paymentMessage(poolId, dealId, 0, digest, 990)
        val vars = mapOf(
            0 to SigmaBridge.byteConst(1), 1 to SigmaBridge.byteConst(0), 2 to SigmaBridge.bytesConst(digest), 3 to SigmaBridge.longConst(990),
            4 to SigmaBridge.bytesConst(ByteArray(5) { it.toByte() }),
            5 to SigmaBridge.bytesCollConst(operators.take(5).map { RosenSchnorr.sign(it, message) }), 6 to SigmaBridge.byteConst(0),
        )
        assertTrue(driver.verifySpend(actionTree, action, listOf(deal, deal, action), listOf(tracker), listOf(dealOut, actionOut), 1000, vars = vars))
    }

    private fun dlog(secret: BigInteger) = sigmastate.crypto.DLogProtocol.DLogProverInput(secret)
}

private fun <A, B> t(a: A, b: B): Tuple2<A, B> = Tuple2.apply(a, b)
private fun reg(id: Int, value: EvaluatedValue<out SType>) = t(SigmaBridge.regId(id), value)

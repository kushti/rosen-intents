package p2pgate.contracts

import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import org.junit.jupiter.api.Test
import sigma.ast.ErgoTree
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import scala.Tuple2

private fun <A, B> t(a: A, b: B): Tuple2<A, B> = Tuple2.apply(a, b)

/**
 * Tests for the vault template `vault.es` (seed/vault.md): the fixed
 * lifecycle core — top-up, two-phase owner withdrawal (announce, then
 * complete after WITHDRAWAL_PERIOD), and the safety invariants — exercised
 * with stub business logic substituted into the BUSINESS_LOGIC slot. No real
 * application logic lives here; the stubs only stand in for the slot.
 *
 * Two stubs are used:
 *  - [STUB_OWNER_ANY]: `proveDlog(ownerKey)` — owner-signed unlock, no amount
 *    checks; used for the core-wrapper tests (R7 preservation, signatures).
 *  - [STUB_CAPPED_PAYOUT]: a partial payout capped at 1 ERG — used to show
 *    that amount policy belongs to the slot, not the core.
 */
class VaultSpec {

    @Test
    fun `1 top-up by a third party without any signature passes`() {
        val fx = VaultFixture()
        assertTrue(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue + MIN_TOPUP)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_TOP_UP)),
            ),
        )
    }

    @Test
    fun `2 top-up below the minimum increment fails`() {
        val fx = VaultFixture()
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue + MIN_TOPUP - 1)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_TOP_UP)),
            ),
        )
    }

    @Test
    fun `3 top-up that clears a pending announcement fails`() {
        val fx = VaultFixture()
        val box = fx.makeVaultBox(announcedHeight = fx.creationHeight)
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.vaultOut(fx.boxValue + MIN_TOPUP)), // R7 dropped
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_TOP_UP)),
            ),
        )
    }

    @Test
    fun `4 top-up that changes the owner key fails`() {
        val fx = VaultFixture()
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue + MIN_TOPUP, owner = fx.otherKey)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_TOP_UP)),
            ),
        )
    }

    @Test
    fun `5 announce by the owner passes`() {
        val fx = VaultFixture()
        assertTrue(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue, announcedHeight = fx.creationHeight.toLong())),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_ANNOUNCE)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `6 announce without the owner signature fails`() {
        val fx = VaultFixture()
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue, announcedHeight = fx.creationHeight.toLong())),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_ANNOUNCE)),
            ),
        )
    }

    @Test
    fun `7 re-announce while a withdrawal is pending fails`() {
        val fx = VaultFixture()
        val box = fx.makeVaultBox(announcedHeight = fx.creationHeight)
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.vaultOut(fx.boxValue, announcedHeight = fx.creationHeight + 10L)),
                height = fx.creationHeight + 10,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_ANNOUNCE)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `8 announce with a backdated height fails`() {
        val fx = VaultFixture()
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue, announcedHeight = fx.creationHeight - 1L)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_ANNOUNCE)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `9 complete withdrawal before the waiting period fails`() {
        val fx = VaultFixture()
        val box = fx.makeVaultBox(announcedHeight = fx.creationHeight)
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.payoutOut(fx.boxValue)),
                height = fx.creationHeight + WITHDRAWAL_PERIOD.toInt() - 1,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_COMPLETE)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `10 complete withdrawal after the waiting period passes`() {
        val fx = VaultFixture()
        val box = fx.makeVaultBox(announcedHeight = fx.creationHeight)
        assertTrue(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.payoutOut(fx.boxValue)),
                height = fx.creationHeight + WITHDRAWAL_PERIOD.toInt(),
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_COMPLETE)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `11 complete withdrawal without an announcement fails`() {
        val fx = VaultFixture()
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.payoutOut(fx.boxValue)),
                height = fx.creationHeight + WITHDRAWAL_PERIOD.toInt(),
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_COMPLETE)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `12 unknown action code fails`() {
        val fx = VaultFixture()
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(40)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `13 unlock with the owner signature passes, without it fails`() {
        val fx = VaultFixture()
        assertTrue(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_UNLOCK)),
                secrets = listOf(fx.ownerKey),
            ),
        )
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, fx.vaultBox,
                inputs = listOf(fx.vaultBox),
                outputs = listOf(fx.vaultOut(fx.boxValue)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_UNLOCK)),
            ),
        )
    }

    @Test
    fun `14 unlock during a pending announcement preserving R7 passes, clearing R7 fails`() {
        val fx = VaultFixture()
        val box = fx.makeVaultBox(announcedHeight = fx.creationHeight)
        val height = fx.creationHeight + WITHDRAWAL_PERIOD.toInt() / 2
        assertTrue(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.vaultOut(fx.boxValue, announcedHeight = fx.creationHeight.toLong())),
                height = height,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_UNLOCK)),
                secrets = listOf(fx.ownerKey),
            ),
        )
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.vaultOut(fx.boxValue)), // R7 dropped
                height = height,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_UNLOCK)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `15 two vault inputs of one owner satisfied by a single output fail`() {
        val fx = VaultFixture()
        val boxA = fx.vaultBox
        val boxB = fx.makeVaultBox(txId = "ef".repeat(32))
        // Without uniqueVaultInput both top-ups would pass against ONE output
        // holding the combined value plus a single minimum increment.
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, boxA,
                inputs = listOf(boxA, boxB),
                outputs = listOf(fx.vaultOut(2 * fx.boxValue + MIN_TOPUP)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_TOP_UP)),
            ),
        )
    }

    @Test
    fun `16 capped-payout stub pays out within the cap and rejects above it`() {
        val fx = VaultFixture(businessLogic = STUB_CAPPED_PAYOUT)
        // 2 ERG box, so that a full drain (2 ERG) exceeds the 1 ERG cap.
        val box = fx.makeVaultBox(value = 2 * fx.boxValue)
        val payout = 500_000_000L // 0.5 ERG, below the 1 ERG cap
        assertTrue(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.vaultOut(2 * fx.boxValue - payout), fx.payoutOut(payout)),
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_UNLOCK)),
                secrets = listOf(fx.ownerKey),
            ),
        )
        assertFalse(
            fx.verifySpend(
                fx.vaultTree, box,
                inputs = listOf(box),
                outputs = listOf(fx.vaultOut(0L), fx.payoutOut(2 * fx.boxValue)), // above the cap
                height = fx.creationHeight,
                vars = mapOf(0 to SigmaBridge.byteConst(ACTION_UNLOCK)),
                secrets = listOf(fx.ownerKey),
            ),
        )
    }

    @Test
    fun `17 template compiles under both network prefixes`() {
        for (prefix in byteArrayOf(
            ContractParams.NETWORK_PREFIX_MAINNET,
            ContractParams.NETWORK_PREFIX_TESTNET,
        )) {
            ContractCompiler.compileResource(
                "vault.es",
                VaultFixture.constants(STUB_OWNER_ANY),
                networkPrefix = prefix,
            )
        }
    }

    companion object {
        // Action codes packed as action * 10 + outputIndex (index 0 throughout).
        const val ACTION_UNLOCK = 0
        const val ACTION_TOP_UP = 10
        const val ACTION_ANNOUNCE = 20
        const val ACTION_COMPLETE = 30

        const val WITHDRAWAL_PERIOD = 100L
        const val MIN_TOPUP = 100_000_000L // 0.1 ERG

        const val STUB_OWNER_ANY = "proveDlog(ownerKey)"

        // Partial payout capped at 1 ERG; amount policy is the slot's job.
        const val STUB_CAPPED_PAYOUT =
            "sigmaProp(SELF.value - selfOut.value > 0L && SELF.value - selfOut.value <= 1000000000L) && proveDlog(ownerKey)"
    }
}

/**
 * Fixture for [VaultSpec]: a fresh owner key per instance and the compiled
 * vault tree. Reuses [OracleFixture]'s prover/verify driver by composition.
 */
class VaultFixture(
    businessLogic: String = VaultSpec.STUB_OWNER_ANY,
) {

    private val driver = OracleFixture()

    val ownerKey = SigmaBridge.dlogRandom()

    /** A second random key, for the wrong-key tests. */
    val otherKey = SigmaBridge.dlogRandom()

    val boxValue: Long = 1_000_000_000L // 1 ERG

    val creationHeight: Int = 1000

    val vaultTree: ErgoTree = ContractCompiler.compileResource(
        "vault.es",
        constants(businessLogic),
    )

    private fun regs(owner: sigmastate.crypto.DLogProtocol.DLogProverInput, announcedHeight: Long?) =
        SigmaBridge.regs(
            buildList {
                add(t(SigmaBridge.regId(4), SigmaBridge.geConst(SigmaBridge.groupElement(SigmaBridge.ecp(owner)))))
                if (announcedHeight != null) {
                    // On-chain registers must be densely packed: once R7 is
                    // set, R5 and R6 must be present too (placeholders here —
                    // the core never reads them, the stub preserves nothing).
                    add(t(SigmaBridge.regId(5), SigmaBridge.bytesConst(ByteArray(0))))
                    add(t(SigmaBridge.regId(6), SigmaBridge.bytesConst(ByteArray(0))))
                    add(t(SigmaBridge.regId(7), SigmaBridge.longConst(announcedHeight)))
                }
            },
        )

    fun makeVaultBox(
        value: Long = boxValue,
        announcedHeight: Int? = null,
        txId: String = "ab".repeat(32),
    ): ErgoBox = SigmaBridge.box(
        value, vaultTree, SigmaBridge.emptyTokens(), regs(ownerKey, announcedHeight?.toLong()),
        txId, 0, creationHeight,
    )

    val vaultBox: ErgoBox = makeVaultBox()

    fun vaultOut(
        value: Long,
        announcedHeight: Long? = null,
        owner: sigmastate.crypto.DLogProtocol.DLogProverInput = ownerKey,
    ): ErgoBoxCandidate =
        SigmaBridge.candidate(
            value, vaultTree, creationHeight, SigmaBridge.emptyTokens(),
            regs(owner, announcedHeight),
        )

    /** Full-exit payout to the owner's P2PK address (action #3 destination). */
    fun payoutOut(value: Long): ErgoBoxCandidate =
        SigmaBridge.candidate(
            value, SigmaBridge.p2pkTree(ownerKey.publicImage()), creationHeight,
            SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs(),
        )

    /** Runs the full prover/interpreter roundtrip for a spend of [selfBox]; returns acceptance. */
    fun verifySpend(
        tree: ErgoTree,
        selfBox: ErgoBox,
        inputs: List<ErgoBox>,
        dataInputs: List<ErgoBox> = emptyList(),
        outputs: List<ErgoBoxCandidate>,
        height: Int,
        timestampMs: Long = OracleFixture.NOW_MS,
        vars: Map<Int, sigma.ast.EvaluatedValue<out sigma.ast.SType>> = emptyMap(),
        secrets: List<sigmastate.crypto.SigmaProtocolPrivateInput<*>> = emptyList(),
    ): Boolean = driver.verifySpend(
        tree, selfBox, inputs, dataInputs, outputs, height, timestampMs, vars, secrets,
    )

    companion object {
        fun constants(businessLogic: String) = mapOf(
            "WITHDRAWAL_PERIOD" to ConstValue.LongNum(VaultSpec.WITHDRAWAL_PERIOD),
            "MIN_TOPUP" to ConstValue.LongNum(VaultSpec.MIN_TOPUP),
            "BUSINESS_LOGIC" to ConstValue.Raw(businessLogic),
            "APP_REGS_PRESERVED" to ConstValue.Raw("true"),
        )
    }
}

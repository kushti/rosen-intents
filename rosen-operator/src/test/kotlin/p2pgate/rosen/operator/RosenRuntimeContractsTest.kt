package p2pgate.rosen.operator

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*

class RosenRuntimeContractsTest {
    @Test
    fun `manifest contracts compile and create digest driven adapter`() {
        val nfts = (0..6).map { String.format("%02x", it + 20).repeat(32) }
        val actions = mapOf(
            "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(nfts[0].hexToBytes()),
            "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(nfts[1].hexToBytes()),
            "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(nfts[2].hexToBytes()),
            "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(nfts[3].hexToBytes()),
            "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(nfts[4].hexToBytes()),
        )
        val deal = ContractCompiler.compileResourceV6("rosen_deal.es", actions)
        val dispute = ContractCompiler.compileResourceV6("rosen_dispute.es", actions)
        val permit = ContractCompiler.compileResourceV6("rosen_permit.es", mapOf("DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes()))))
        val pool = ContractCompiler.compileResourceV6("rosen_pool.es", actions + mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
            "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(nfts[5].hexToBytes()),
            "TOP_UP_ACTION_NFT" to ConstValue.Bytes(nfts[6].hexToBytes()),
        ))
        val settlementConstants = mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000),
            "UI_FEE_BPS" to ConstValue.LongNum(5L),
        )
        val sourceReport = ContractCompiler.compileResourceV6("rosen_deal_source_report.es", settlementConstants)
        val serviceMerge = ContractCompiler.compileResourceV6("rosen_deal_service_merge.es", settlementConstants)
        val noDealMerge = ContractCompiler.compileResourceV6("rosen_deal_no_deal_merge.es", settlementConstants)
        val userPayout = ContractCompiler.compileResourceV6("rosen_deal_user_payout.es", settlementConstants)
        val open = ContractCompiler.compileResourceV6("rosen_deal_open_dispute.es", mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        ))
        val admission = ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf(
            "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
            "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        ))
        val topUp = ContractCompiler.compileResourceV6("rosen_pool_top_up.es")
        val vault = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
            "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000),
            "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "WITHDRAWAL_DELAY" to ConstValue.Raw("5040L"),
            "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720L),
            "UI_FEE_BPS" to ConstValue.LongNum(5L),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
            "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
            "UI_RECIPIENT_HASH" to ConstValue.Bytes(ByteArray(32) { 8 }),
        ))
        val manifest = DeploymentManifest(
            deploymentId = ByteArray(32) { 4 },
            poolScriptHash = SigmaBridge.blake2b256(pool.bytes()).toHex(),
            vaultScriptHash = SigmaBridge.blake2b256(vault.bytes()).toHex(), dealScriptHash = SigmaBridge.blake2b256(deal.bytes()).toHex(),
            disputeScriptHash = SigmaBridge.blake2b256(dispute.bytes()).toHex(),
            permitScriptHash = SigmaBridge.blake2b256(permit.bytes()).toHex(),
            actionScripts = mapOf(
                nfts[5] to SigmaBridge.blake2b256(admission.bytes()).toHex(),
                nfts[0] to SigmaBridge.blake2b256(sourceReport.bytes()).toHex(),
                nfts[3] to SigmaBridge.blake2b256(serviceMerge.bytes()).toHex(),
                nfts[2] to SigmaBridge.blake2b256(noDealMerge.bytes()).toHex(),
                nfts[4] to SigmaBridge.blake2b256(userPayout.bytes()).toHex(),
                nfts[1] to SigmaBridge.blake2b256(open.bytes()).toHex(),
                nfts[6] to SigmaBridge.blake2b256(topUp.bytes()).toHex(),
            ),
            admitOperatorActionNft = nfts[5], topUpActionNft = nfts[6], sourceReportActionNft = nfts[0],
            openDisputeActionNft = nfts[1], serviceMergeActionNft = nfts[3], noDealMergeActionNft = nfts[2], userPayoutActionNft = nfts[4],
            operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32), emptyTree = ByteArray(33),
            dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
            vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
            uiRecipientHash = ByteArray(32) { 8 },
        )
        val contracts = RosenRuntimeContracts(manifest, "testnet")
        assertNotNull(contracts.adapter())
    }

    @Test
    fun `digest based AVL prover and group decoder support live transactions`() {
        val empty = SigmaBridge.avlEmptyInsertOnly(40, 32)
        val expected = empty.tree()
        val key = ByteArray(40) { 1 }
        val value = ByteArray(32) { 2 }
        empty.insert(key, value)
        val expectedProof = empty.proof()
        val updatedDigest = SigmaBridge.collFrom(empty.digest())

        val restored = SigmaBridge.avlEmptyInsertOnly(40, 32)
        restored.insert(key, value)
        val proof = restored.proof()
        assertTrue(expectedProof.contentEquals(proof))
        assertTrue(SigmaBridge.avlDigest(restored.tree().updateDigest(SigmaBridge.collFrom(restored.digest()))).contentEquals(SigmaBridge.avlDigest(expected.updateDigest(updatedDigest))))

        val publicKey = RosenSchnorr.publicKey(java.math.BigInteger.TEN)
        val decoded = SigmaBridge.groupElement(publicKey)
        assertTrue(SigmaBridge.avlDigest(expected).isNotEmpty())
        assertTrue((decoded.encoded.toArray() as ByteArray).contentEquals(publicKey))
    }
}

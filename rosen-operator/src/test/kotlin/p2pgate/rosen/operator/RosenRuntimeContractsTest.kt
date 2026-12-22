package p2pgate.rosen.operator

import kotlin.test.Test
import kotlin.test.assertEquals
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
        val permit = ContractCompiler.compileResourceV6("rosen_permit.es", mapOf(
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(nfts[6].hexToBytes()),
        ))
        val pool = ContractCompiler.compileResourceV6("rosen_pool.es", actions + mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
            "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(nfts[5].hexToBytes()),
            "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(nfts[6].hexToBytes()),
        ))
        val dissolveAction = ContractCompiler.compileResourceV6("rosen_pool_dissolve.es", mapOf(
            "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(nfts[6].hexToBytes()),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
            "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
        ))
        val settlementConstants = actions + mapOf(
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
        val open = ContractCompiler.compileResourceV6("rosen_deal_open_dispute.es", actions + mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        ))
        val admission = ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf(
            "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
            "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(nfts[5].hexToBytes()),
        ))
        val vault = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
            "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000),
            "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
            "UI_FEE_BPS" to ConstValue.LongNum(5L),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
            "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
            "UI_RECIPIENT_HASH" to ConstValue.Bytes(ByteArray(32) { 8 }),
        ) + RosenTiming.DEFAULT.compilerConstants())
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
                nfts[6] to SigmaBridge.blake2b256(dissolveAction.bytes()).toHex(),
            ),
            admitOperatorActionNft = nfts[5], sourceReportActionNft = nfts[0],
            openDisputeActionNft = nfts[1], serviceMergeActionNft = nfts[3], noDealMergeActionNft = nfts[2], userPayoutActionNft = nfts[4],
            dissolveActionNft = nfts[6],
            operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32), emptyTree = ByteArray(33),
            dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
            vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
            uiRecipientHash = ByteArray(32) { 8 },
        )
        val contracts = RosenRuntimeContracts(manifest, "testnet")
        assertNotNull(contracts.adapter())
    }

    @Test
    fun `default live manifest has current fee-output safety hashes and grace profile only changes the vault`() {
        val actionIds = listOf(
            "a727e720fce7d52dd6429db7d727de090a4bb0c3f0857c7c03c33416d5694df6",
            "0d4b5d8392f3626b88c1e25020b7776abe45a0178b5b704ae5ab3b49a44784d2",
            "4c4283962aa26ea330b6bac09b6b26ccbfa12a0c8948220719b56a4d7158a099",
            "357ee9bf0a67266524c3c353af56022003e5a725a99dbbddab8cc612262d5e07",
            "9fc987615a0deab32d0a2250c62c93dc6dd4fb02dfee5f8524aa52cfd3a54b03",
            "019a15e137f59cd3014b5442bd1a332393d408493e95f82addd36a0f2af5a776",
            "1a".repeat(32),
        )
        val manifest = liveManifest(
            "00173ff7092f265c17d4a6dc373e501f9f167666b16fb342c2c7ec5da76a5c45",
            "42d54a518c1e8f1aa8618971578224b5c6378a19dd4491fcad76afa9ec45ba4b",
            "9d526aaf6aec905684079cb00c6868d50e5aec8631d664d5b067b57c9d15030c",
            "7f2d344d42968f72ec93f8f38c9f1617c699a4205caf161f5fb9fc66c457bdcd",
            "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU",
            actionIds,
        )
        RosenRuntimeContracts(manifest, "mainnet")
        assertEquals("701a180ebdb121451b9cbf7f35e77c520b7b4e89a3efdf9a60654db2ab92c301", manifest.poolScriptHash)
        assertEquals("ff486e021cba8299750d4deacf925828b72e78aaa730deaff0a2ea4e07a0350f", manifest.vaultScriptHash)
        assertEquals("c0756a1ea558b0cf70ad6c3a2cf91d248dacc9ae640b19468e710f1a81ba9bd0", manifest.dealScriptHash)
        assertEquals("c0da0a70917d698af7d7eaef7ee59ad806c90118c7465fe7fa5ba854149053c3", manifest.disputeScriptHash)
        assertEquals("013b4270360333daa529fbf8d740c7b5327793c6a33c9f8734daebc10ad3470d", manifest.permitScriptHash)
        assertEquals(
            mapOf(
                actionIds[0] to "92cb905c7d2fb51b9f8511baa1d5e4b91f4191e8cad38fdcd58e5eb74ed97631",
                actionIds[1] to "4806cadec59cafa490663c0aafc8d5032ad54451236dbfa4dc262f68d01d6bc7",
                actionIds[2] to "7e77f941d6e030a15273bde842321580e35287565616f0d7565ae8584ec7eb4e",
                actionIds[3] to "6e5cffd7230981f7fb87f87996f2984ee4e2f58b62fd5de76a67114c7e90838e",
                actionIds[4] to "e2c057086d64ca906e2386cab6f3e965dff22aa23102151e5e02614a55c1a0e8",
                actionIds[5] to "77ed26775d4d5215dfa62eb777feb8cfd0615817e4123487f0a178957a6950bd",
                actionIds[6] to "2ac8758d660a39239abc88a427a71df7b0ebbdc5494e91b9ed1582d037343127",
            ),
            manifest.actionScripts,
        )

        val fiveBlock = liveManifest(
            "00173ff7092f265c17d4a6dc373e501f9f167666b16fb342c2c7ec5da76a5c45",
            "42d54a518c1e8f1aa8618971578224b5c6378a19dd4491fcad76afa9ec45ba4b",
            "9d526aaf6aec905684079cb00c6868d50e5aec8631d664d5b067b57c9d15030c",
            "7f2d344d42968f72ec93f8f38c9f1617c699a4205caf161f5fb9fc66c457bdcd",
            "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU",
            actionIds,
            RosenTiming.FIVE_BLOCK_CANARY,
        )
        RosenRuntimeContracts(fiveBlock, "mainnet")
        assertEquals(RosenTiming.FIVE_BLOCK_CANARY, fiveBlock.timing)
        assertTrue(fiveBlock.vaultScriptHash != manifest.vaultScriptHash)
        assertEquals(manifest.actionScripts, fiveBlock.actionScripts)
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

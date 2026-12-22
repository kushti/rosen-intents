// This box: Rosen collateral vault.
// TopUp and Freeze are disabled in this version. Commit, final settlement,
// AnnounceWithdrawal, and CompleteWithdrawal may spend the vault.
//
// TOKENS
//   tokens(0): vault NFT, identifies the vault and its deals.
//   tokens(1): collateral; positive in every non-terminal vault.
//   tokens(2): deal tokens; one moves into each new deal and returns on merge.
//
// REGISTERS
//   R4: GroupElement owner key used for the service signature.
//   R5: insert-only AvlTree mapping nonce+1 to dealId.
//   R6: last committed nonce, initially -1.
//   R7: withdrawal announcement height, 0 when not announced.
//   R8: [outstanding collateral, flags]; flag 0 operating, flag 1 frozen.
//   R9: attestation pool NFT id.
//
// CONTEXT VAR 0 (every action): Byte actionCode*10 + outputIndex. Commit uses
// the low digit for the recreated vault output; merge branches use only the
// action code because their deal action selects the settlement outputs.
//
// COMMIT (code 0)
//   Inputs: 0 vault.
//   Data-inputs: 0 source tracker; 1 destination tracker when distinct, or the
//     distinct attestation tracker when source=destination; 2 distinct
//     attestation tracker when all three pool ids differ. Shared roles reuse the
//     matching tracker. Tracker tokens(0) is the role pool NFT; R4 contains
//     operator keys and R6 contains formation/quorum/voting parameters.
//   Outputs: var 0 vault; var 7 new deal.
//   Tokens: preserve vault NFT; subtract collateral and one deal token; issue
//     deal tokens(0)=one deal token and tokens(1)=reserved collateral.
//   Registers: read vault R4-R9 and tracker R4/R6. Preserve vault R4/R7/R9,
//     insert into R5, increment R6, add payout to R8 outstanding, and preserve
//     R8 flags. New deal R4=dealId, R5=backup recipient hash, R6=[vaultId,
//     sourcePoolId, destinationPoolId, attestationPoolId, uiRecipientHash],
//     R7=[nonce,payout,commitHeight,ACTIVE,0,maxDisputeNanoErg,flags=0], R8=empty.
//   Vars: 1 canonical terms; 2 service signature; 3 attestation indices;
//     4 attestation signatures; 5 AVL insert proof; 7 deal output index.
//
// NO DEAL MERGE (code 2), SERVICE MERGE (code 3), USER PAYOUT (code 4)
//   Inputs: 0 vault; 1 authenticated deal; 2 action box; optional 3 tracker and
//     4 dispute required by the deal action.
//   Data-inputs: none read by this vault script; the deal action reads role
//     trackers. Deal R6(0) must equal vault tokens(0), and deal tokens(0) must
//     equal vault tokens(2). The deal action validates vault R4-R9 and all token
//     transitions. No additional context vars are read by this vault script.
//   Outputs: the deal action selects the vault output (NoDealMerge/UserPayout
//     var 1, ServiceMerge var 6) and the recreated action output (var 0).
//
// TOP UP (code 1; disabled for now)
//   Intended to add collateral/ERG while preserving vault registers and token
//   ids. Currently only var 0 is checked; no inputs, data-inputs, outputs,
//   tokens, or registers are validated.
// FREEZE (code 5; disabled for now)
//   Intended to set R8 frozen using equivocation evidence. Currently only var 0
//   is checked; no evidence inputs, data-inputs, outputs, tokens, or registers
//   are validated.
// ANNOUNCE WITHDRAWAL (code 6)
//   Inputs: 0 vault.
//   Data-inputs: none.
//   Outputs: var 0 recreates the identical vault except R7 >= HEIGHT.
//   Conditions: old R7=0 and proveDlog(R4). R7 cannot later be cleared or moved.
// COMPLETE WITHDRAWAL (code 7)
//   Inputs: 0 vault.
//   Data-inputs: none.
//   Outputs: owner-selected; the vault and all its tokens may be drained.
//   Conditions: HEIGHT > R7+5040 and proveDlog(R4). Open deals are stranded.
//
// Compile-time UI settings: UI_FEE_BPS=5; UI_RECIPIENT_HASH is the 32-byte
// blake2b256 hash of the UI recipient's propositionBytes.
{
  val DEAL_DOMAIN = fromBase16("52494431")
  val SERVICE_DOMAIN = fromBase16("52495331")
  val ATTEST_DOMAIN = fromBase16("52494131")
  val vaultTokens = SELF.tokens
  val vaultNftId = vaultTokens(0)._1
  val collateralTokenId = vaultTokens(1)._1
  val collateral = vaultTokens(1)._2
  val dealTokenId = vaultTokens(2)._1
  val dealTokenBalance = vaultTokens(2)._2
  val vaultState = SELF.R8[Coll[Long]].get
  val vaultOutstanding = vaultState(0)
  val vaultFlags = vaultState(1)
  val vaultOwnerKey = SELF.R4[GroupElement].get
  val vaultAttestationPoolId = SELF.R9[Coll[Byte]].get

  // A formed tracker has the deployment script, eight key slots, and 5-of-8/180 parameters.
  val trackerValid = { (tracker: Box) =>
    val keys = tracker.R4[Coll[Coll[Byte]]].get
    val params = tracker.R6[Coll[Long]].get
    blake2b256(tracker.propositionBytes) == %%TRACKER_SCRIPT_HASH%% &&
    keys.size == 8 &&
    params(0) == 8L && params(1) == 5L && params(2) == 180L
  }

  val actionSelector = getVar[Byte](0).get
  val action = actionSelector / 10
  val actionIndex = actionSelector % 10
  val commit = 0
  val topUp = 1
  val noDealMerge = 2
  val userPayout = 4
  val freeze = 5
  val announceWithdrawal = 6
  val completeWithdrawal = 7

  if (action == commit) {
    // Commit a deal.
    // 1. Decode canonical terms and derive dealId.
    val terms = getVar[Coll[Byte]](1).get
    val sourceAddressLength = Global.fromBigEndianBytes[Short](terms.slice(77, 79)).toInt
    val depositLengthPosition = 79 + sourceAddressLength
    val depositStart = depositLengthPosition + 2
    val depositLength = Global.fromBigEndianBytes[Short](terms.slice(depositLengthPosition, depositStart)).toInt
    val backupStart = depositStart + depositLength
    val backupRecipientHash = terms.slice(backupStart, backupStart + 32)
    val receivingLengthPosition = backupStart + 76
    val receivingStart = receivingLengthPosition + 2
    val receivingLength = Global.fromBigEndianBytes[Short](terms.slice(receivingLengthPosition, receivingStart)).toInt
    val tailStart = receivingStart + receivingLength

    val nonce = Global.fromBigEndianBytes[Long](terms.slice(33, 41))
    val sourceChain = Global.fromBigEndianBytes[Int](terms.slice(41, 45))
    val destinationChain = Global.fromBigEndianBytes[Int](terms.slice(backupStart + 40, backupStart + 44))
    val sourceAmount = Global.fromBigEndianBytes[Long](terms.slice(backupStart + 32, backupStart + 40))
    val minimumReceiveAmount = Global.fromBigEndianBytes[Long](terms.slice(tailStart, tailStart + 8))
    val signedAt = Global.fromBigEndianBytes[Long](terms.slice(tailStart + 8, tailStart + 16))
    val sourcePoolId = terms.slice(tailStart + 16, tailStart + 48)
    val destinationPoolId = terms.slice(tailStart + 48, tailStart + 80)
    val payoutAmount = Global.fromBigEndianBytes[Long](terms.slice(tailStart + 80, tailStart + 88))
    val maxDisputeNanoErg = Global.fromBigEndianBytes[Long](terms.slice(tailStart + 88, tailStart + 96))
    val dealId = blake2b256(DEAL_DOMAIN ++ terms)

    // 2. Require version 1, canonical length, this vault, 1..256-byte addresses,
    // the next nonce, nonnegative chain ids/time, positive amounts, the minimum
    // payout, and enough ERG for both dispute boxes.
    val termsValid =
      terms(0) == 1 &&
      terms.size == tailStart + 96 &&
      terms.slice(1, 33) == vaultNftId &&
      sourceAddressLength >= 1 && sourceAddressLength <= 256 &&
      depositLength >= 1 && depositLength <= 256 &&
      receivingLength >= 1 && receivingLength <= 256 &&
      nonce == SELF.R6[Long].get + 1L &&
      sourceChain >= 0L && destinationChain >= 0L &&
      sourceAmount > 0L && minimumReceiveAmount > 0L && signedAt >= 0L &&
      payoutAmount >= %%MIN_PAYOUT_AMOUNT%% &&
      maxDisputeNanoErg >= 2L * %%DISPUTE_MIN_NANOERG%%

    // 3. Select pool trackers by role position; check NFTs and formation.
    val sourceTracker = CONTEXT.dataInputs(0)
    val destinationTracker = if (destinationPoolId == sourcePoolId) {
      sourceTracker
    } else {
      CONTEXT.dataInputs(1)
    }
    val attestationTracker = if (vaultAttestationPoolId == sourcePoolId) {
      sourceTracker
    } else if (vaultAttestationPoolId == destinationPoolId) {
      destinationTracker
    } else {
      CONTEXT.dataInputs(if (sourcePoolId == destinationPoolId) 1 else 2)
    }
    // Role NFTs must match the terms and vault R9; shared pools reuse one tracker.
    val trackersValid =
      sourceTracker.tokens(0)._1 == sourcePoolId &&
      destinationTracker.tokens(0)._1 == destinationPoolId &&
      attestationTracker.tokens(0)._1 == vaultAttestationPoolId &&
      Coll(sourceTracker, destinationTracker, attestationTracker).forall(trackerValid)

    // 4. Verify vault R4 over RIS1 || terms; only the 65-byte signature core is read,
    // and unsigned scalars avoid sign-bit and nonce-grinding requirements.
    val serviceSignature = getVar[Coll[Byte]](2).get
    val serviceR = serviceSignature.slice(0, 33)
    val serviceA = decodePoint(serviceR)
    val serviceZ = Global.fromBigEndianBytes[UnsignedBigInt](serviceSignature.slice(33, 65))
    val serviceE = Global.fromBigEndianBytes[UnsignedBigInt](blake2b256(
      serviceR ++ SERVICE_DOMAIN ++ terms ++ vaultOwnerKey.getEncoded
    ))
    val serviceValid = groupGenerator.expUnsigned(serviceZ) == serviceA.multiply(vaultOwnerKey.expUnsigned(serviceE))

    // 5. Require exactly five strictly increasing operator indices and valid
    // Schnorr signatures over RIA1 || attestationPoolId || dealId.
    val stampMessage = ATTEST_DOMAIN ++ vaultAttestationPoolId ++ dealId
    val operatorIndices = getVar[Coll[Byte]](3).get
    val signatures = getVar[Coll[Coll[Byte]]](4).get
    val attestationKeys = attestationTracker.R4[Coll[Coll[Byte]]].get
    val signaturePositions = Coll(0, 1, 2, 3, 4)
    val stampValid = operatorIndices.size == 5 && signatures.size == 5 &&
      operatorIndices(0) < operatorIndices(1) && operatorIndices(1) < operatorIndices(2) &&
      operatorIndices(2) < operatorIndices(3) && operatorIndices(3) < operatorIndices(4) &&
      signaturePositions.forall({ (signatureIndex: Int) =>
        val operatorIndex = operatorIndices(signatureIndex).toInt
        val pubKeyBytes = attestationKeys(operatorIndex)
        val signature = signatures(signatureIndex)
        val signatureR = signature.slice(0, 33)
        val signatureNoncePoint = decodePoint(signatureR)
        val responseScalar = Global.fromBigEndianBytes[UnsignedBigInt](signature.slice(33, 65))
        val challengeScalar = Global.fromBigEndianBytes[UnsignedBigInt](blake2b256(signatureR ++ stampMessage ++ pubKeyBytes))
        groupGenerator.expUnsigned(responseScalar) == signatureNoncePoint.multiply(decodePoint(pubKeyBytes).expUnsigned(challengeScalar))
      })

    // 6. Commit only while unfrozen and before the withdrawal grace expires;
    // reserve strictly less than the free collateral and keep one deal token in reserve.
    val announcedHeight = SELF.R7[Long].getOrElse(0L)
    val operating = vaultFlags == 0L &&
      (announcedHeight == 0L || HEIGHT <= announcedHeight + %%WITHDRAWAL_COMMIT_GRACE%%)
    val quotaValid = payoutAmount < collateral && dealTokenBalance > 1L

    // 7. Fund the deal minimum, dispute reserve, and five settlement outputs;
    // the bound also prevents overflow and leaves the vault ERG minimum.
    val dealErg = %%DEAL_MIN_NANOERG%% + maxDisputeNanoErg + %%SETTLEMENT_RESERVE%%
    val ergValid = maxDisputeNanoErg <= SELF.value - %%DEAL_MIN_NANOERG%% - %%SETTLEMENT_RESERVE%% - %%VAULT_MIN_NANOERG%%

    // 8. Insert dealId at the 8-byte nonce+1 key with a valid insert-only proof.
    val inserted = SELF.R5[AvlTree].get.insert(Coll((longToByteArray(nonce + 1L), dealId)), getVar[Coll[Byte]](5).get)
    // 9. Select the recreated vault and new deal outputs.
    val vaultOut = OUTPUTS(actionIndex)
    val dealOut = OUTPUTS(getVar[Byte](7).get)

    // 10. Preserve the vault script, NFT, owner, withdrawal state, flags, and
    // attestation pool; subtract exact deal ERG/collateral/one deal token,
    // install the new tree and nonce, and add the payout to outstanding quota.
    val vaultOutValid = vaultOut.propositionBytes == SELF.propositionBytes &&
      vaultOut.value == SELF.value - dealErg &&
      vaultOut.tokens(0)._1 == vaultNftId &&
      vaultOut.tokens(1)._1 == collateralTokenId &&
      vaultOut.tokens(1)._2 == collateral - payoutAmount &&
      vaultOut.tokens(2)._1 == dealTokenId &&
      vaultOut.tokens(2)._2 == dealTokenBalance - 1L &&
      vaultOut.R4[GroupElement].get == vaultOwnerKey &&
      vaultOut.R5[AvlTree].get == inserted.get &&
      vaultOut.R6[Long].get == nonce &&
      vaultOut.R7[Long].getOrElse(0L) == announcedHeight &&
      vaultOut.R8[Coll[Long]].get == Coll(vaultOutstanding + payoutAmount, vaultFlags) &&
      vaultOut.R9[Coll[Byte]].get == vaultAttestationPoolId

    // 11. Require the deployment deal script and exact funding; issue one deal
    // token plus the reserved collateral; bind dealId, backup hash, vault/pool/UI
    // references, current commit height, ACTIVE state, and an empty origin id.
    val dealOutValid =
      blake2b256(dealOut.propositionBytes) == %%DEAL_SCRIPT_HASH%% &&
      dealOut.value == dealErg &&
      dealOut.tokens(0)._1 == dealTokenId && dealOut.tokens(0)._2 == 1L &&
      dealOut.tokens(1)._1 == collateralTokenId && dealOut.tokens(1)._2 == payoutAmount &&
      dealOut.R4[Coll[Byte]].get == dealId &&
      dealOut.R5[Coll[Byte]].get == backupRecipientHash &&
      dealOut.R6[Coll[Coll[Byte]]].get == Coll(
        vaultNftId, sourcePoolId, destinationPoolId, vaultAttestationPoolId, %%UI_RECIPIENT_HASH%%
      ) &&
      dealOut.R7[Coll[Long]].get == Coll(
        nonce, payoutAmount, HEIGHT.toLong, 0L, 0L, maxDisputeNanoErg, 0L
      ) &&
      dealOut.R8[Coll[Byte]].get.size == 0

    // 12. Commit only when every check above holds.
    sigmaProp(termsValid && trackersValid && serviceValid && stampValid &&
      operating && quotaValid && ergValid && vaultOutValid && dealOutValid)
  } else if (action == topUp) {
    sigmaProp(false)
  } else if (action >= noDealMerge && action <= userPayout) {
    // NoDealMerge/ServiceMerge/UserPayout: Require this vault at input 0 and the
    // deployment deal at input 1, with the vault's deal-token id and vault NFT in
    // deal R6. The deal validates the recreated vault, reports, fees, and tracker
    // transitions in rosen_deal.es.
    val deal = INPUTS(1)
    sigmaProp(
      INPUTS(0).id == SELF.id &&
      blake2b256(deal.propositionBytes) == %%DEAL_SCRIPT_HASH%% &&
      deal.tokens(0)._1 == dealTokenId &&
      deal.R6[Coll[Coll[Byte]]].get(0) == vaultNftId
    )
  } else if (action == freeze) {
    sigmaProp(false)
  } else if (action == announceWithdrawal) {
    // Announce withdrawal once under the vault owner key. Preserve every other
    // value, token, and register; only the announcement height may change.
    val announcedHeight = SELF.R7[Long].getOrElse(0L)
    val vaultOut = OUTPUTS(actionIndex)
    val vaultOutValid = vaultOut.propositionBytes == SELF.propositionBytes &&
      vaultOut.value >= SELF.value &&
      vaultOut.tokens == vaultTokens &&
      vaultOut.R4[GroupElement].get == vaultOwnerKey &&
      vaultOut.R5[AvlTree].get == SELF.R5[AvlTree].get &&
      vaultOut.R6[Long].get == SELF.R6[Long].get &&
      vaultOut.R7[Long].getOrElse(0L) >= HEIGHT &&
      vaultOut.R8[Coll[Long]].get == vaultState &&
      vaultOut.R9[Coll[Byte]].get == vaultAttestationPoolId
    sigmaProp(announcedHeight == 0L && vaultOutValid) && proveDlog(vaultOwnerKey)
  } else if (action == completeWithdrawal) {
    // Complete withdrawal after the delay under the vault owner key. Any open
    // deals are abandoned and their boxes can no longer be settled.
    val announcedHeight = SELF.R7[Long].getOrElse(0L)
    sigmaProp(
      announcedHeight > 0L &&
      HEIGHT - announcedHeight > 5040L
    ) && proveDlog(vaultOwnerKey)
  } else {
    // Reject unknown action codes.
    sigmaProp(false)
  }
}

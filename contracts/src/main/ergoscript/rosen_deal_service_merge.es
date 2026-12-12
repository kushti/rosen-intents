// ServiceMerge: settle a service-favored merge after a destination PAID report.
//
// TOKENS
//   Action tokens(0): ServiceMerge action NFT, preserved in the action output.
//   Vault tokens(0): vault NFT; tokens(1): collateral, increased by payout minus
//     success fees; tokens(2): deal-token id, increased by one.
//   Deal tokens(0): spent deal token; tokens(1): collateral split between vault
//     and four fee outputs. Each tracker tokens(0) identifies its pool role;
//     destination tracker tokens(1) receives one dispute token in dispute form.
//   Fee outputs contain only collateral; each also carries FEE_OUTPUT_NANOERG.
//
// REGISTERS
//   Vault R4=owner key, R5=deals AVL tree, R6=last nonce, R7=withdrawal height,
//     R8=[outstanding,flags], R9=attestation pool id. Only R8 outstanding
//     changes, decreasing by payoutAmount; all other registers are preserved.
//   Deal R4=dealId, R5=backup hash, R6=[vaultId,sourcePoolId,destinationPoolId,
//     attestationPoolId,uiRecipientHash], R7=[nonce,payout,commitHeight,status,
//     serviceDeadline,maxDisputeNanoErg,flags], R8=origin deal id.
//   Tracker R4=operator keys, R5=dispute AVL tree, R6=pool parameters,
//     R7=pool fee recipient hash, R8=RSN id, R9=[operatorTokenId,disputeTokenId].
//     All registers are preserved when the destination tracker is recreated.
//   Dispute R4=origin, R5=vaultId||nonce, R6=[createdHeight,votingDeadline,kind,
//     result,finalHeight], R7=[destinationPoolId,dealId], R9=paid event digest.
//     R8 votes are not read by this action.
//
// TRANSACTIONS
//   Inputs: 0 vault; 1 deal; 2 this action. Dispute form adds 3 destination
//     tracker and 4 finalized destination PAID dispute.
//   Data-inputs: direct form lists source, destination, and attestation role
//     trackers; dispute form lists source and any distinct attestation tracker.
//     Roles sharing a pool id reuse one tracker. Destination is an input in
//     dispute form and is not duplicated as a data-input.
//   Outputs: var 0 low digit recreated action; var 6 vault; vars 7/8/9 source,
//     destination, attestation pool fee outputs; var 10 UI fee output;
//     var 11 recreated destination tracker in dispute form.
//   Context vars: 0=actionCode*10+actionOutputIndex; 1=report form (0 direct,
//     1 dispute); 2=eventDigest; 3=reportHeight; 4=five destination operator
//     indices and 5=their signatures (direct only); 6=vault output; 7-10=fee
//     outputs as above; 11=tracker output (dispute only).
{
  val PAYMENT_DOMAIN = fromBase16("52495031")

  val v = getVar[Byte](0).get
  val action = v / 10
  val serviceMerge = 3
  val actionOut = OUTPUTS(v % 10)
  val actionPreserved =
    action == serviceMerge && INPUTS(2).id == SELF.id &&
    actionOut.propositionBytes == SELF.propositionBytes &&
    actionOut.value >= SELF.value && actionOut.tokens == SELF.tokens

  val trackerValid = { (tracker: Box) =>
    val keys = tracker.R4[Coll[Coll[Byte]]].get
    val params = tracker.R6[Coll[Long]].get
    blake2b256(tracker.propositionBytes) == %%TRACKER_SCRIPT_HASH%% &&
    keys.size == 8 && params(0) == 8L && params(1) == 5L && params(2) == 180L
  }

  val deal = INPUTS(1)
  val dealId = deal.R4[Coll[Byte]].get
  val dealRefs = deal.R6[Coll[Coll[Byte]]].get
  val dealNumbers = deal.R7[Coll[Long]].get
  val payoutAmount = dealNumbers(1)
  val dealTokenId = deal.tokens(0)._1
  val collateralTokenId = deal.tokens(1)._1
  val vault = INPUTS(0)
  val vaultTokens = vault.tokens
  val vaultNftId = vaultTokens(0)._1
  val vaultCollateral = vaultTokens(1)._2
  val vaultDealTokens = vaultTokens(2)._2
  val vaultState = vault.R8[Coll[Long]].get
  val vaultOutstanding = vaultState(0)
  val vaultFlags = vaultState(1)

  // Authenticate the deal core, vault NFT, token ids, and exact reserved amount.
  val counterpartsValid =
    blake2b256(deal.propositionBytes) == %%DEAL_SCRIPT_HASH%% &&
    dealRefs(0) == vaultNftId &&
    dealTokenId == vaultTokens(2)._1 &&
    collateralTokenId == vaultTokens(1)._1 &&
    deal.tokens(1)._2 == payoutAmount

  val reportForm = getVar[Byte](1).get
  val eventDigest = getVar[Coll[Byte]](2).get
  val reportHeight = getVar[Long](3).get
  val disputePresent = reportForm == 1
  val sourceTracker = CONTEXT.dataInputs(0)
  val destinationTracker = if (disputePresent) {
    INPUTS(3)
  } else if (dealRefs(2) == dealRefs(1)) {
    sourceTracker
  } else {
    CONTEXT.dataInputs(1)
  }
  val destinationDispute = if (disputePresent) INPUTS(4) else deal
  val destinationTrackerOut = if (disputePresent) OUTPUTS(getVar[Byte](11).get) else deal
  val sourcePoolId = dealRefs(1)
  val destinationPoolId = dealRefs(2)
  val attestationPoolId = dealRefs(3)
  val attestationTracker = if (attestationPoolId == sourcePoolId) {
    sourceTracker
  } else if (attestationPoolId == destinationPoolId) {
    destinationTracker
  } else {
    CONTEXT.dataInputs(if (disputePresent || sourcePoolId == destinationPoolId) 1 else 2)
  }

  // Role NFTs must match and all selected trackers must be formed.
  val trackersValid =
    sourceTracker.tokens(0)._1 == sourcePoolId &&
    destinationTracker.tokens(0)._1 == destinationPoolId &&
    attestationTracker.tokens(0)._1 == attestationPoolId &&
    Coll(sourceTracker, destinationTracker, attestationTracker).forall(trackerValid)

  // Direct form requires a 32-byte digest, fresh report height, and exactly five
  // sorted destination-key signatures over the destination payment message.
  val paymentMessage = PAYMENT_DOMAIN ++ destinationPoolId ++ dealId ++
    fromBase16("01") ++ eventDigest ++ longToByteArray(reportHeight)
  val directValid = if (reportForm == 0) {
    val destinationKeys = destinationTracker.R4[Coll[Coll[Byte]]].get
    val indices = getVar[Coll[Byte]](4).get
    val signatures = getVar[Coll[Coll[Byte]]](5).get
    eventDigest.size == 32 &&
    reportHeight >= dealNumbers(2) &&
    HEIGHT - reportHeight >= 0L && HEIGHT - reportHeight <= 30L &&
    indices.size == 5 && signatures.size == 5 &&
    indices(0) < indices(1) && indices(1) < indices(2) &&
    indices(2) < indices(3) && indices(3) < indices(4) &&
    Coll(0, 1, 2, 3, 4).forall({ (i: Int) =>
      val pubKeyBytes = destinationKeys(indices(i).toInt)
      val signature = signatures(i)
      val signatureR = signature.slice(0, 33)
      val a = decodePoint(signatureR)
      val z = Global.fromBigEndianBytes[UnsignedBigInt](signature.slice(33, 65))
      val e = Global.fromBigEndianBytes[UnsignedBigInt](blake2b256(signatureR ++ paymentMessage ++ pubKeyBytes))
      groupGenerator.expUnsigned(z) == a.multiply(decodePoint(pubKeyBytes).expUnsigned(e))
    })
  } else {
    true
  }

  // Dispute form requires kind-1 PAID with matching report height/digest and
  // atomic dispute-token/ERG return while preserving every tracker register.
  val disputeValid = if (disputePresent) {
    val trackerTokens = destinationTracker.tokens
    val trackerTokenIds = destinationTracker.R9[Coll[Coll[Byte]]].get
    val disputeNumbers = destinationDispute.R6[Coll[Long]].get
    blake2b256(destinationDispute.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
    destinationDispute.tokens(0)._1 == trackerTokenIds(1) &&
    destinationDispute.R4[Coll[Byte]].get == deal.R8[Coll[Byte]].get &&
    destinationDispute.R5[Coll[Byte]].get == vaultNftId ++ longToByteArray(dealNumbers(0)) &&
    disputeNumbers(2) == 1L && disputeNumbers(3) == 1L && disputeNumbers(4) == reportHeight &&
    destinationDispute.R7[Coll[Coll[Byte]]].get == Coll(destinationPoolId, dealId) &&
    destinationDispute.R9[Coll[Byte]].get == eventDigest &&
    destinationTrackerOut.propositionBytes == destinationTracker.propositionBytes &&
    destinationTrackerOut.value == destinationTracker.value + destinationDispute.value &&
    destinationTrackerOut.tokens == trackerTokens.updated(1, (trackerTokens(1)._1, trackerTokens(1)._2 + 1L)) &&
    destinationTrackerOut.R4[Coll[Coll[Byte]]].get == destinationTracker.R4[Coll[Coll[Byte]]].get &&
    destinationTrackerOut.R5[AvlTree].get == destinationTracker.R5[AvlTree].get &&
    destinationTrackerOut.R6[Coll[Long]].get == destinationTracker.R6[Coll[Long]].get &&
    destinationTrackerOut.R7[Coll[Byte]].get == destinationTracker.R7[Coll[Byte]].get &&
    destinationTrackerOut.R8[Coll[Byte]].get == destinationTracker.R8[Coll[Byte]].get &&
    destinationTrackerOut.R9[Coll[Coll[Byte]]].get == trackerTokenIds
  } else {
    true
  }

  // Pay 5 bps independently to each pool and the compile-time UI success rate.
  val poolFee = (payoutAmount.toBigInt * 5L / 10000L).toLong
  val uiFee = (payoutAmount.toBigInt * %%UI_FEE_BPS%% / 10000L).toLong
  val totalFee = 3L * poolFee + uiFee
  val feeOutputs = Coll(
    OUTPUTS(getVar[Byte](7).get),
    OUTPUTS(getVar[Byte](8).get),
    OUTPUTS(getVar[Byte](9).get),
    OUTPUTS(getVar[Byte](10).get)
  )
  val feeRecipients = Coll(
    sourceTracker.R7[Coll[Byte]].get,
    destinationTracker.R7[Coll[Byte]].get,
    attestationTracker.R7[Coll[Byte]].get,
    dealRefs(4)
  )
  val feeAmounts = Coll(poolFee, poolFee, poolFee, uiFee)

  // Every fee output has exact minimum ERG, recipient hash, and collateral amount.
  val feesValid = Coll(0, 1, 2, 3).forall({ (i: Int) =>
    val out = feeOutputs(i)
    out.value == %%FEE_OUTPUT_NANOERG%% &&
    blake2b256(out.propositionBytes) == feeRecipients(i) &&
    out.tokens == Coll((collateralTokenId, feeAmounts(i)))
  })

  // Return collateral minus success fees and the deal token, reduce outstanding
  // quota, preserve other vault fields, and deduct four fee-output ERG amounts.
  val vaultOut = OUTPUTS(getVar[Byte](6).get)
  val vaultOutValid =
    vaultOut.propositionBytes == vault.propositionBytes &&
    vaultOut.value == vault.value + deal.value - 4L * %%FEE_OUTPUT_NANOERG%% &&
    vaultOut.tokens(0)._1 == vaultNftId &&
    vaultOut.tokens(1)._1 == collateralTokenId &&
    vaultOut.tokens(1)._2 == vaultCollateral + payoutAmount - totalFee &&
    vaultOut.tokens(2)._1 == dealTokenId && vaultOut.tokens(2)._2 == vaultDealTokens + 1L &&
    vaultOut.R4[GroupElement].get == vault.R4[GroupElement].get &&
    vaultOut.R5[AvlTree].get == vault.R5[AvlTree].get &&
    vaultOut.R6[Long].get == vault.R6[Long].get &&
    vaultOut.R7[Long].get == vault.R7[Long].get &&
    vaultOut.R8[Coll[Long]].get == Coll(vaultOutstanding - payoutAmount, vaultFlags) &&
    vaultOut.R9[Coll[Byte]].get == vault.R9[Coll[Byte]].get

  // Require USER_PAID, a known report form, safe fee arithmetic, and all transitions.
  sigmaProp(
    actionPreserved && counterpartsValid &&
    dealNumbers(3) == 1L && (reportForm == 0 || reportForm == 1) &&
    vaultOutstanding >= payoutAmount && trackersValid && directValid && disputeValid && feesValid && vaultOutValid
  )
}

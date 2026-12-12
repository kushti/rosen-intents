// NoDealMerge: return all reserved collateral and deal ERG to the vault.
//
// TOKENS
//   Action tokens(0): NoDealMerge action NFT, preserved in the action output.
//   Vault tokens(0): vault NFT; tokens(1): collateral, increased by payout;
//     tokens(2): deal-token id, increased by one.
//   Deal tokens(0): spent deal token; tokens(1): reserved collateral returned
//     to the vault. Tracker tokens(0): source pool NFT; tokens(1): dispute token,
//     incremented by one when a source NOT_PAID dispute is consumed.
//
// REGISTERS
//   Vault R4=owner key, R5=deals AVL tree, R6=last nonce, R7=withdrawal height,
//     R8=[outstanding,flags], R9=attestation pool id. Output preserves all but
//     R8 outstanding, which decreases by exactly payoutAmount.
//   Deal R4=dealId, R5=backup hash, R6=[vaultId,sourcePoolId,destinationPoolId,
//     attestationPoolId,uiRecipientHash], R7=[nonce,payout,commitHeight,status,
//     serviceDeadline,maxDisputeNanoErg,flags], R8=origin deal id.
//   Tracker R4=operator keys, R5=dispute AVL tree, R6=pool parameters,
//     R7=fee recipient hash, R8=RSN id, R9=[operatorTokenId,disputeTokenId];
//     all are preserved. Dispute R4=origin, R5=vaultId||nonce, R6=[createdHeight,
//     votingDeadline,kind,result,finalHeight], R7=[poolId,dealId]. R8/R9 are not
//     read by this action.
//
// TRANSACTIONS
//   Inputs: 0 vault; 1 deal; 2 this action. If the source flag is set, add
//     3 source tracker and 4 finalized source NOT_PAID dispute.
//   Data-inputs: none.
//   Outputs: var 0 low digit recreated action; var 1 recreated vault;
//     var 4 recreated source tracker when a dispute is consumed. All deal ERG
//     returns to the vault; dispute ERG/token returns to the tracker.
//   Context vars: 0=actionCode*10+actionOutputIndex; 1=vault output;
//     4=source tracker output (dispute form only). No other vars are read.
{
  val v = getVar[Byte](0).get
  val action = v / 10
  val noDealMerge = 2
  val actionOut = OUTPUTS(v % 10)
  val actionPreserved =
    action == noDealMerge && INPUTS(2).id == SELF.id &&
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

  val sourceFlag = dealNumbers(6) % 2L == 1L
  val sourceTracker = if (sourceFlag) INPUTS(3) else deal
  val sourceDispute = if (sourceFlag) INPUTS(4) else deal
  val sourceTrackerOut = if (sourceFlag) OUTPUTS(getVar[Byte](4).get) else deal

  // With a source dispute, require formed source tracker, kind-0 NOT_PAID result,
  // matching origin/vault/nonce/pool/deal, and atomic token/ERG return.
  val sourceReportValid = if (sourceFlag) {
    val trackerTokens = sourceTracker.tokens
    val trackerTokenIds = sourceTracker.R9[Coll[Coll[Byte]]].get
    val disputeNumbers = sourceDispute.R6[Coll[Long]].get
    trackerValid(sourceTracker) &&
    sourceTracker.tokens(0)._1 == dealRefs(1) &&
    blake2b256(sourceDispute.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
    sourceDispute.tokens(0)._1 == trackerTokenIds(1) &&
    sourceDispute.R4[Coll[Byte]].get == deal.R8[Coll[Byte]].get &&
    sourceDispute.R5[Coll[Byte]].get == vaultNftId ++ longToByteArray(dealNumbers(0)) &&
    disputeNumbers(2) == 0L && disputeNumbers(3) == 2L &&
    sourceDispute.R7[Coll[Coll[Byte]]].get == Coll(dealRefs(1), dealId) &&
    sourceTrackerOut.propositionBytes == sourceTracker.propositionBytes &&
    sourceTrackerOut.value == sourceTracker.value + sourceDispute.value &&
    sourceTrackerOut.tokens == trackerTokens.updated(1, (trackerTokens(1)._1, trackerTokens(1)._2 + 1L)) &&
    sourceTrackerOut.R4[Coll[Coll[Byte]]].get == sourceTracker.R4[Coll[Coll[Byte]]].get &&
    sourceTrackerOut.R5[AvlTree].get == sourceTracker.R5[AvlTree].get &&
    sourceTrackerOut.R6[Coll[Long]].get == sourceTracker.R6[Coll[Long]].get &&
    sourceTrackerOut.R7[Coll[Byte]].get == sourceTracker.R7[Coll[Byte]].get &&
    sourceTrackerOut.R8[Coll[Byte]].get == sourceTracker.R8[Coll[Byte]].get &&
    sourceTrackerOut.R9[Coll[Coll[Byte]]].get == trackerTokenIds
  } else {
    true
  }

  // Preserve the vault and its registers, return all collateral/ERG and one deal
  // token, and subtract exactly payoutAmount from outstanding quota.
  val vaultOut = OUTPUTS(getVar[Byte](1).get)
  val vaultOutValid =
    vaultOut.propositionBytes == vault.propositionBytes &&
    vaultOut.value == vault.value + deal.value &&
    vaultOut.tokens(0)._1 == vaultNftId &&
    vaultOut.tokens(1)._1 == collateralTokenId && vaultOut.tokens(1)._2 == vaultCollateral + payoutAmount &&
    vaultOut.tokens(2)._1 == dealTokenId && vaultOut.tokens(2)._2 == vaultDealTokens + 1L &&
    vaultOut.R4[GroupElement].get == vault.R4[GroupElement].get &&
    vaultOut.R5[AvlTree].get == vault.R5[AvlTree].get &&
    vaultOut.R6[Long].get == vault.R6[Long].get &&
    vaultOut.R7[Long].get == vault.R7[Long].get &&
    vaultOut.R8[Coll[Long]].get == Coll(vaultOutstanding - payoutAmount, vaultFlags) &&
    vaultOut.R9[Coll[Byte]].get == vault.R9[Coll[Byte]].get

  // Require ACTIVE status, H0+360 expiry, sufficient quota, and all transitions.
  sigmaProp(
    actionPreserved && counterpartsValid &&
    dealNumbers(3) == 0L && HEIGHT > dealNumbers(2) + 360L &&
    vaultOutstanding >= payoutAmount && sourceReportValid && vaultOutValid
  )
}

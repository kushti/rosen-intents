// UserPayout: pay the backup recipient after the service deadline.
//
// TOKENS
//   Action tokens(0): UserPayout action NFT, preserved in the action output.
//   Vault tokens(0): vault NFT; tokens(1): collateral, preserved; tokens(2):
//     deal-token id, increased by one. Deal tokens(0): spent deal token;
//     tokens(1): collateral paid to three pool fees, UI, and backup outputs.
//   Tracker tokens(0): role pool NFT; destination tracker tokens(1) receives
//     one dispute token when a destination NOT_PAID dispute is consumed.
//   Every pool/UI/backup output contains only collateral and FEE_OUTPUT_NANOERG.
//
// REGISTERS
//   Vault R4=owner key, R5=deals AVL tree, R6=last nonce, R7=withdrawal height,
//     R8=[outstanding,flags], R9=attestation pool id. Only R8 outstanding
//     changes, decreasing by payoutAmount; all other registers are preserved.
//   Deal R4=dealId, R5=backup recipient hash, R6=[vaultId,sourcePoolId,
//     destinationPoolId,attestationPoolId,uiRecipientHash], R7=[nonce,payout,
//     commitHeight,status,serviceDeadline,maxDisputeNanoErg,flags], R8=origin.
//   Tracker R4=operator keys, R5=dispute AVL tree, R6=pool parameters,
//     R7=pool fee recipient hash, R8=RSN id, R9=[operatorTokenId,disputeTokenId].
//     The dispute script preserves all registers when recreating the destination tracker.
//   Dispute R4=origin, R5=vaultId||nonce, R6=[createdHeight,votingDeadline,kind,
//     result,finalHeight], R7=[destinationPoolId,dealId]. This action reads only
//     the dispute template and finalHeight.
//
// TRANSACTIONS
//   Inputs: 0 vault; 1 deal; 2 this action. If the destination flag is set, add
//     3 destination tracker and 4 finalized destination NOT_PAID dispute.
//   Data-inputs: source, destination, and attestation role trackers without a
//     dispute; otherwise source and any distinct attestation tracker. Roles
//     sharing a pool id reuse one tracker. Destination is an input in dispute
//     form and is not duplicated as a data-input.
//   Outputs: var 1 vault; vars 2/3/4 source, destination, attestation pool fees;
//     var 5 UI fee; var 6 backup payout; 6 recreated action; optional 7 recreated
//     destination tracker in dispute form.
//   Context vars: 0=actionCode*10+selfOutputIndex (not read here); 1=vault output;
//     2-5=pool and UI fee outputs as above; 6=backup output. No report-signature
//     vars are read by this action.
{
  val actionInputValid = INPUTS(2).id == SELF.id
  val actionNftValid = SELF.tokens.size == 1 && SELF.tokens(0)._1 == %%USER_PAYOUT_ACTION_NFT%% && SELF.tokens(0)._2 == 1L
  val actionOut = OUTPUTS(6)
  val actionPreserved =
    actionOut.propositionBytes == SELF.propositionBytes &&
    actionOut.value >= SELF.value && actionOut.tokens == SELF.tokens

  val trackerValid = { (tracker: Box) =>
    val keys = tracker.R4[Coll[Coll[Byte]]].get
    val params = tracker.R6[Coll[Long]].get
    blake2b256(tracker.propositionBytes) == %%TRACKER_SCRIPT_HASH%% &&
    keys.size == 8 && params(0) == 8L && params(1) == 5L && params(2) == 180L
  }

  val deal = INPUTS(1)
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

  val disputePresent = dealNumbers(6) >= 2L
  val sourceTracker = CONTEXT.dataInputs(0)
  val destinationTracker = if (disputePresent) {
    INPUTS(3)
  } else if (dealRefs(2) == dealRefs(1)) {
    sourceTracker
  } else {
    CONTEXT.dataInputs(1)
  }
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

  // The dispute script authenticates the NOT_PAID report, deal relation, and refund.
  val disputeValid = if (disputePresent) {
    val destinationDispute = INPUTS(4)
    val disputeNumbers = destinationDispute.R6[Coll[Long]].get
    blake2b256(destinationDispute.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
    disputeNumbers(4) > 0L
  } else {
    true
  }

  // Pay 20 bps to payment pools, 5 bps to attestation, and double the UI rate.
  val poolFee = (payoutAmount.toBigInt * 20L / 10000L).toLong
  val attestationFee = (payoutAmount.toBigInt * 5L / 10000L).toLong
  val uiFee = (payoutAmount.toBigInt * (2L * %%UI_FEE_BPS%%) / 10000L).toLong
  val totalFee = 2L * poolFee + attestationFee + uiFee
  val backupAmount = payoutAmount - totalFee
  val feeOutputIndices = Coll(getVar[Byte](2).get, getVar[Byte](3).get, getVar[Byte](4).get, getVar[Byte](5).get, getVar[Byte](6).get)
  val feeOutputs = Coll(
    OUTPUTS(feeOutputIndices(0)),
    OUTPUTS(feeOutputIndices(1)),
    OUTPUTS(feeOutputIndices(2)),
    OUTPUTS(feeOutputIndices(3)),
    OUTPUTS(feeOutputIndices(4))
  )
  val feeRecipients = Coll(
    sourceTracker.R7[Coll[Byte]].get,
    destinationTracker.R7[Coll[Byte]].get,
    attestationTracker.R7[Coll[Byte]].get,
    dealRefs(4),
    deal.R5[Coll[Byte]].get
  )
  val feeAmounts = Coll(poolFee, poolFee, attestationFee, uiFee, backupAmount)

  // Every fee obligation has its own output, even when roles share a recipient.
  val feeOutputsDistinct =
    feeOutputIndices(0) != feeOutputIndices(1) && feeOutputIndices(0) != feeOutputIndices(2) &&
    feeOutputIndices(0) != feeOutputIndices(3) && feeOutputIndices(0) != feeOutputIndices(4) &&
    feeOutputIndices(1) != feeOutputIndices(2) && feeOutputIndices(1) != feeOutputIndices(3) &&
    feeOutputIndices(1) != feeOutputIndices(4) && feeOutputIndices(2) != feeOutputIndices(3) &&
    feeOutputIndices(2) != feeOutputIndices(4) && feeOutputIndices(3) != feeOutputIndices(4)

  // Every pool/UI/backup output has exact minimum ERG, recipient hash, and amount.
  val feePositions = Coll(0, 1, 2, 3, 4)
  val feesValid = feeOutputsDistinct && feePositions.forall({ (feeIndex: Int) =>
    val feeOutput = feeOutputs(feeIndex)
    feeOutput.value == %%FEE_OUTPUT_NANOERG%% &&
    blake2b256(feeOutput.propositionBytes) == feeRecipients(feeIndex) &&
    feeOutput.tokens == Coll((collateralTokenId, feeAmounts(feeIndex)))
  })

  // Preserve vault collateral, return the deal token and remaining deal ERG,
  // reduce outstanding quota, and preserve every other vault register.
  val vaultOut = OUTPUTS(getVar[Byte](1).get)
  val vaultOutValid =
    vaultOut.propositionBytes == vault.propositionBytes &&
    vaultOut.value == vault.value + deal.value - 5L * %%FEE_OUTPUT_NANOERG%% &&
    vaultOut.tokens(0)._1 == vaultNftId &&
    vaultOut.tokens(1)._1 == collateralTokenId && vaultOut.tokens(1)._2 == vaultCollateral &&
    vaultOut.tokens(2)._1 == dealTokenId && vaultOut.tokens(2)._2 == vaultDealTokens + 1L &&
    vaultOut.R4[GroupElement].get == vault.R4[GroupElement].get &&
    vaultOut.R5[AvlTree].get == vault.R5[AvlTree].get &&
    vaultOut.R6[Long].get == vault.R6[Long].get &&
    vaultOut.R7[Long].get == vault.R7[Long].get &&
    vaultOut.R8[Coll[Long]].get == Coll(vaultOutstanding - payoutAmount, vaultFlags) &&
    vaultOut.R9[Coll[Byte]].get == vault.R9[Coll[Byte]].get

  // Require USER_PAID, an expired deadline, safe fee arithmetic, and all transitions.
  sigmaProp(
    actionInputValid && actionNftValid && actionPreserved && counterpartsValid &&
    dealNumbers(3) == 1L && HEIGHT > dealNumbers(4) &&
    vaultOutstanding >= payoutAmount && trackersValid && disputeValid && feesValid && vaultOutValid
  )
}

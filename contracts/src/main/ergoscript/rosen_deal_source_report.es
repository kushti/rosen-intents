// SourceReport: apply a source payment report and move the deal to USER_PAID.
//
// TOKENS
//   Action tokens(0): SourceReport action NFT, preserved in the action output.
//   Deal tokens(0): deal token; tokens(1): reserved collateral; both preserved.
//   Tracker tokens(0): source pool NFT; tokens(1): dispute token, incremented
//     by one when a dispute is consumed. Dispute tokens(0): the same dispute
//     token, destroyed with the spent dispute.
//
// REGISTERS
//   Deal R4=dealId, R5=backup hash, R6=[vaultId,sourcePoolId,destinationPoolId,
//     attestationPoolId,uiRecipientHash], R7=[nonce,payout,commitHeight,status,
//     serviceDeadline,maxDisputeNanoErg,flags], R8=origin deal id. Output keeps
//     everything except R7 status/serviceDeadline.
//   Tracker R4=operator keys, R5=dispute AVL tree, R6=pool parameters,
//     R7=fee recipient hash, R8=RSN id, R9=[operatorTokenId,disputeTokenId].
//     All are preserved; this action reads R4/R6 for authentication and R9 for
//     the dispute token id.
//   Dispute R4=origin deal id, R5=vaultId||nonce, R6=[createdHeight,
//     votingDeadline,kind,result,finalHeight], R7=[poolId,dealId], R9=paid event
//     digest. R8 votes are not read by this action.
//
// TRANSACTIONS
//   Inputs: 0 deal; 2 this action. Dispute form adds 3 source tracker and
//     4 finalized source PAID dispute. Input 1 is not read.
//   Data-inputs: direct form 0 formed source tracker; dispute form none.
//   Outputs: var 0 low digit selects recreated action; var 6 recreated deal;
//     dispute form var 11 recreated source tracker. Deal value/tokens are
//     preserved; dispute ERG and one dispute token return to the tracker.
//   Context vars: 0=actionCode*10+actionOutputIndex; 1=report form (0 direct,
//     1 dispute); 2=eventDigest; 3=reportHeight; 4=five operator indices and
//     5=their signatures (direct only); 6=deal output; 11=tracker output
//     (dispute only).
{
  val PAYMENT_DOMAIN = fromBase16("52495031")
  val v = getVar[Byte](0).get
  val action = v / 10
  val sourceReport = 0
  val actionOut = OUTPUTS(v % 10)
  val actionPreserved =
    action == sourceReport && INPUTS(2).id == SELF.id &&
    actionOut.propositionBytes == SELF.propositionBytes &&
    actionOut.value >= SELF.value && actionOut.tokens == SELF.tokens

  val trackerValid = { (tracker: Box) =>
    val keys = tracker.R4[Coll[Coll[Byte]]].get
    val params = tracker.R6[Coll[Long]].get
    blake2b256(tracker.propositionBytes) == %%TRACKER_SCRIPT_HASH%% &&
    keys.size == 8 && params(0) == 8L && params(1) == 5L && params(2) == 180L
  }

  val deal = INPUTS(0)
  val dealId = deal.R4[Coll[Byte]].get
  val dealRefs = deal.R6[Coll[Coll[Byte]]].get
  val dealNumbers = deal.R7[Coll[Long]].get
  val sourcePoolId = dealRefs(1)
  val reportForm = getVar[Byte](1).get
  val eventDigest = getVar[Coll[Byte]](2).get
  val reportHeight = getVar[Long](3).get
  val disputePresent = reportForm == 1
  val sourceTracker = if (disputePresent) INPUTS(3) else CONTEXT.dataInputs(0)
  val sourceDispute = if (disputePresent) INPUTS(4) else deal
  val sourceTrackerOut = if (disputePresent) OUTPUTS(getVar[Byte](11).get) else deal

  // Authenticate the deal core and formed source tracker, and bind the action output.
  val counterpartsValid =
    blake2b256(deal.propositionBytes) == %%DEAL_SCRIPT_HASH%% &&
    trackerValid(sourceTracker) && sourceTracker.tokens(0)._1 == sourcePoolId

  // Direct reports are fresh, digest-sized, and signed by five sorted source keys.
  val paymentMessage = PAYMENT_DOMAIN ++ sourcePoolId ++ dealId ++
    fromBase16("00") ++ eventDigest ++ longToByteArray(reportHeight)
  val directValid = if (reportForm == 0) {
    val sourceKeys = sourceTracker.R4[Coll[Coll[Byte]]].get
    val indices = getVar[Coll[Byte]](4).get
    val signatures = getVar[Coll[Coll[Byte]]](5).get
    eventDigest.size == 32 &&
    reportHeight >= dealNumbers(2) &&
    HEIGHT - reportHeight >= 0L && HEIGHT - reportHeight <= 30L &&
    indices.size == 5 && signatures.size == 5 &&
    indices(0) < indices(1) && indices(1) < indices(2) &&
    indices(2) < indices(3) && indices(3) < indices(4) &&
    Coll(0, 1, 2, 3, 4).forall({ (i: Int) =>
      val pubKeyBytes = sourceKeys(indices(i).toInt)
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

  // Dispute reports are kind-0 PAID with matching finalHeight/digest, origin,
  // vault/nonce, pool/deal, and atomic dispute-token/ERG return.
  val disputeValid = if (disputePresent) {
    val trackerTokens = sourceTracker.tokens
    val trackerTokenIds = sourceTracker.R9[Coll[Coll[Byte]]].get
    val disputeNumbers = sourceDispute.R6[Coll[Long]].get
    blake2b256(sourceDispute.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
    sourceDispute.tokens(0)._1 == trackerTokenIds(1) &&
    sourceDispute.R4[Coll[Byte]].get == deal.R8[Coll[Byte]].get &&
    sourceDispute.R5[Coll[Byte]].get == dealRefs(0) ++ longToByteArray(dealNumbers(0)) &&
    disputeNumbers(2) == 0L && disputeNumbers(3) == 1L && disputeNumbers(4) == reportHeight &&
    sourceDispute.R7[Coll[Coll[Byte]]].get == Coll(sourcePoolId, dealId) &&
    sourceDispute.R9[Coll[Byte]].get == eventDigest &&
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

  // Preserve deal funds and terms, but set USER_PAID and reportHeight+180 as the
  // service deadline. All other nonce, quota, and dispute flags remain unchanged.
  val dealOut = OUTPUTS(getVar[Byte](6).get)
  val dealOutValid =
    dealOut.propositionBytes == deal.propositionBytes &&
    dealOut.value == deal.value && dealOut.tokens == deal.tokens &&
    dealOut.R4[Coll[Byte]].get == dealId &&
    dealOut.R5[Coll[Byte]].get == deal.R5[Coll[Byte]].get &&
    dealOut.R6[Coll[Coll[Byte]]].get == dealRefs &&
    dealOut.R7[Coll[Long]].get == dealNumbers.updated(3, 1L).updated(4, reportHeight + 180L) &&
    dealOut.R8[Coll[Byte]].get == deal.R8[Coll[Byte]].get

  // Require ACTIVE input and a valid direct or dispute source report.
  sigmaProp(
    actionPreserved && counterpartsValid && dealNumbers(3) == 0L &&
    (reportForm == 0 || reportForm == 1) && directValid && disputeValid && dealOutValid
  )
}

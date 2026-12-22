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
//     This action reads R4/R6 for authentication; the dispute script preserves
//     tracker fields and validates its token/ERG refund.
//   Dispute R4=origin deal id, R5=vaultId||nonce, R6=[createdHeight,
//     votingDeadline,kind,result,finalHeight], R7=[poolId,dealId], R9=paid event
//     digest. This action reads only finalHeight and the paid event digest.
//
// TRANSACTIONS
//   Inputs: 0 deal; 2 this action. Dispute form adds 3 source tracker and
//     4 finalized source PAID dispute. Input 1 is not read.
//   Data-inputs: direct form 0 formed source tracker; dispute form none.
//   Outputs: 0 recreated deal selected by var 6; 1 recreated action; optional
//     2 recreated source tracker in dispute form. Deal value and tokens are
//     preserved; dispute ERG and one dispute token return to the tracker.
//   Context vars: 0=actionCode*10+selfOutputIndex (not read here); 1=report form
//     (0 direct, 1 dispute); 2=eventDigest; 3=reportHeight; 4=five operator indices
//     and 5=their signatures (direct only); 6=deal output.
{
  val PAYMENT_DOMAIN = fromBase16("52495031")
  val actionInputValid = INPUTS(2).id == SELF.id
  val actionNftValid = SELF.tokens.size == 1 && SELF.tokens(0)._1 == %%SOURCE_REPORT_ACTION_NFT%% && SELF.tokens(0)._2 == 1L
  val actionOut = OUTPUTS(1)
  val actionPreserved =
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

  // Authenticate the deal core and formed source tracker.
  val counterpartsValid =
    blake2b256(deal.propositionBytes) == %%DEAL_SCRIPT_HASH%% &&
    trackerValid(sourceTracker) && sourceTracker.tokens(0)._1 == sourcePoolId

  // Direct reports are fresh, digest-sized, and signed by five sorted source keys.
  val paymentMessage = PAYMENT_DOMAIN ++ sourcePoolId ++ dealId ++
    fromBase16("00") ++ eventDigest ++ longToByteArray(reportHeight)
  val directValid = if (reportForm == 0) {
    val sourceKeys = sourceTracker.R4[Coll[Coll[Byte]]].get
    val operatorIndices = getVar[Coll[Byte]](4).get
    val signatures = getVar[Coll[Coll[Byte]]](5).get
    val signaturePositions = Coll(0, 1, 2, 3, 4)
    eventDigest.size == 32 &&
    reportHeight >= dealNumbers(2) &&
    HEIGHT - reportHeight >= 0L && HEIGHT - reportHeight <= 30L &&
    operatorIndices.size == 5 && signatures.size == 5 &&
    operatorIndices(0) < operatorIndices(1) && operatorIndices(1) < operatorIndices(2) &&
    operatorIndices(2) < operatorIndices(3) && operatorIndices(3) < operatorIndices(4) &&
    signaturePositions.forall({ (signatureIndex: Int) =>
      val operatorIndex = operatorIndices(signatureIndex).toInt
      val pubKeyBytes = sourceKeys(operatorIndex)
      val signature = signatures(signatureIndex)
      val signatureR = signature.slice(0, 33)
      val signatureNoncePoint = decodePoint(signatureR)
      val responseScalar = Global.fromBigEndianBytes[UnsignedBigInt](signature.slice(33, 65))
      val challengeScalar = Global.fromBigEndianBytes[UnsignedBigInt](blake2b256(signatureR ++ paymentMessage ++ pubKeyBytes))
      groupGenerator.expUnsigned(responseScalar) == signatureNoncePoint.multiply(decodePoint(pubKeyBytes).expUnsigned(challengeScalar))
    })
  } else {
    true
  }

  // The dispute script authenticates the report, deal relation, and tracker refund.
  val disputeValid = if (disputePresent) {
    val sourceDispute = INPUTS(4)
    val disputeNumbers = sourceDispute.R6[Coll[Long]].get
    blake2b256(sourceDispute.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
    disputeNumbers(4) == reportHeight &&
    sourceDispute.R9[Coll[Byte]].get == eventDigest
  } else {
    true
  }

  // Preserve deal funds and terms, but set USER_PAID and reportHeight+180 as the
  // service deadline. All other nonce, quota, and dispute flags remain unchanged.
  val dealOut = OUTPUTS(getVar[Byte](6).get)
  val dealNumbersWithState = dealNumbers.updated(3, 1L)
  val expectedDealNumbers = dealNumbersWithState.updated(4, reportHeight + 180L)
  val dealOutValid =
    dealOut.propositionBytes == deal.propositionBytes &&
    dealOut.value == deal.value && dealOut.tokens == deal.tokens &&
    dealOut.R4[Coll[Byte]].get == dealId &&
    dealOut.R5[Coll[Byte]].get == deal.R5[Coll[Byte]].get &&
    dealOut.R6[Coll[Coll[Byte]]].get == dealRefs &&
    dealOut.R7[Coll[Long]].get == expectedDealNumbers &&
    dealOut.R8[Coll[Byte]].get == deal.R8[Coll[Byte]].get

  // Require ACTIVE input and a valid direct or dispute source report.
  sigmaProp(
    actionInputValid && actionNftValid && actionPreserved && counterpartsValid && dealNumbers(3) == 0L &&
    (reportForm == 0 || reportForm == 1) && directValid && disputeValid && dealOutValid
  )
}

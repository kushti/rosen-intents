// DissolvePool: a 5-of-8 operator quorum permanently dissolves a formed pool.
//
// TOKENS
//   Action tokens(0): Dissolve action NFT, spent to authorize dissolution.
//   Tracker tokens(0): pool NFT burned; tokens(1): remaining dispute tokens
//     burned. Permits tokens(0): all eight operator tokens burned; tokens(1):
//     each operator's RSN stake returned to that permit owner's P2PK output.
//   No output may contain the pool NFT, operator token, or dispute token.
//
// REGISTERS
//   Tracker R4=eight 33-byte operator keys, R6=[8,5,180,operatorRsnStake,
//     operatorErgStake], R7=fee recipient hash, R8=RSN token id,
//     R9=[operatorTokenId,disputeTokenId].
//   Permit R4=owner key, R5=pool NFT, R6=operator index.
//
// TRANSACTIONS
//   Inputs: 0 tracker; 1 fee/change input (not a permit); 2 this action;
//     3..10 all eight permits in operator-index order. Exactly 11 inputs.
//   Outputs: 0..7 owner P2PK refunds with the permit ERG and RSN stake;
//     8 tracker residual ERG to tracker R7; optional exact action successor
//     and fee/change outputs follow.
//   Context vars: 0=30 (DissolvePool); 1=five sorted
//     operator-index bytes; 2=five 65-byte Schnorr signatures over
//     "RPD1" || poolNftId || tracker.id.
{
  val actionInputValid = INPUTS(2).id == SELF.id
  val actionNftValid = SELF.tokens.size == 1 && SELF.tokens(0)._1 == %%DISSOLVE_ACTION_NFT%% && SELF.tokens(0)._2 == 1L
  val inputCountValid = INPUTS.size == 11
  val feeInputNotPermit = blake2b256(INPUTS(1).propositionBytes) != %%PERMIT_SCRIPT_HASH%%

  val tracker = INPUTS(0)
  val trackerKeys = tracker.R4[Coll[Coll[Byte]]].get
  val trackerParams = tracker.R6[Coll[Long]].get
  val trackerTokenIds = tracker.R9[Coll[Coll[Byte]]].get
  val feeRecipientHash = tracker.R7[Coll[Byte]].get
  val poolNft = tracker.tokens(0)._1
  val operatorTokenId = trackerTokenIds(0)
  val disputeTokenId = trackerTokenIds(1)
  val rsnTokenId = tracker.R8[Coll[Byte]].get
  val operatorRsnStake = trackerParams(3)

  // The tracker must be a formed pool with eight keys and exactly pool/dispute tokens.
  val trackerValid =
    blake2b256(tracker.propositionBytes) == %%TRACKER_SCRIPT_HASH%% &&
    tracker.tokens.size == 2 &&
    tracker.tokens(0)._2 == 1L && tracker.tokens(1)._1 == disputeTokenId &&
    poolNft.size == 32 && operatorTokenId.size == 32 && disputeTokenId.size == 32 &&
    rsnTokenId.size == 32 && feeRecipientHash.size == 32 &&
    poolNft != disputeTokenId && operatorTokenId != poolNft && operatorTokenId != disputeTokenId &&
    trackerKeys.size == 8 &&
    trackerKeys.forall({ (key: Coll[Byte]) => key.size == 33 }) &&
    trackerParams.size == 5 && trackerParams(0) == 8L && trackerParams(1) == 5L &&
    trackerParams(2) == 180L && operatorRsnStake > 0L &&
    trackerTokenIds.size == 2

  // All eight permits are spent in index order; each owner gets its exact ERG and RSN.
  val permitsValid = Coll(0, 1, 2, 3, 4, 5, 6, 7).forall({ (i: Int) =>
    val permit = INPUTS(3 + i)
    val refund = OUTPUTS(i)
    val ownerKey = permit.R4[Coll[Byte]].get
    blake2b256(permit.propositionBytes) == %%PERMIT_SCRIPT_HASH%% &&
    permit.tokens.size == 2 &&
    permit.tokens(0)._1 == operatorTokenId && permit.tokens(0)._2 == 1L &&
    permit.tokens(1)._1 == rsnTokenId && permit.tokens(1)._2 == operatorRsnStake &&
    permit.R5[Coll[Byte]].get == poolNft &&
    permit.R6[Long].get == i.toLong &&
    ownerKey == trackerKeys(i) &&
    refund.propositionBytes == proveDlog(decodePoint(ownerKey)).propBytes &&
    refund.value == permit.value &&
    refund.tokens == Coll((rsnTokenId, operatorRsnStake))
  })

  // Five distinct sorted operator indices sign the domain-separated pool message.
  val operatorIndices = getVar[Coll[Byte]](1).get
  val signatures = getVar[Coll[Coll[Byte]]](2).get
  val dissolveMessage = fromBase16("52504431") ++ poolNft ++ tracker.id
  val quorumValid =
    operatorIndices.size == 5 && signatures.size == 5 &&
    operatorIndices(0) < operatorIndices(1) && operatorIndices(1) < operatorIndices(2) &&
    operatorIndices(2) < operatorIndices(3) && operatorIndices(3) < operatorIndices(4) &&
    Coll(0, 1, 2, 3, 4).forall({ (signatureIndex: Int) =>
      val operatorIndex = operatorIndices(signatureIndex).toInt
      val signature = signatures(signatureIndex)
      if (operatorIndex < 0 || operatorIndex >= 8 || signature.size != 65) {
        false
      } else {
        val pubKeyBytes = trackerKeys(operatorIndex)
        val signatureR = signature.slice(0, 33)
        val signatureNoncePoint = decodePoint(signatureR)
        val responseScalar = Global.fromBigEndianBytes[UnsignedBigInt](signature.slice(33, 65))
        val challengeScalar = Global.fromBigEndianBytes[UnsignedBigInt](blake2b256(signatureR ++ dissolveMessage ++ pubKeyBytes))
        groupGenerator.expUnsigned(responseScalar) == signatureNoncePoint.multiply(decodePoint(pubKeyBytes).expUnsigned(challengeScalar))
      }
    })

  // Burn the pool NFT, operator tokens, and dispute tokens: no output may carry them.
  val burnValid = OUTPUTS.forall({ (out: Box) =>
    out.tokens.forall({ (token: (Coll[Byte], Long)) =>
      token._1 != poolNft && token._1 != operatorTokenId && token._1 != disputeTokenId
    })
  })

  // The shared dissolve NFT may be burned or kept only in one exact action successor.
  val actionOutputs = OUTPUTS.filter({ (out: Box) =>
    out.tokens.exists({ (token: (Coll[Byte], Long)) => token._1 == %%DISSOLVE_ACTION_NFT%% })
  })
  val actionCustodyValid = if (actionOutputs.size == 0) {
    true
  } else if (actionOutputs.size == 1) {
    val actionOut = actionOutputs(0)
    actionOut.propositionBytes == SELF.propositionBytes &&
    actionOut.value >= SELF.value && actionOut.tokens == SELF.tokens
  } else {
    false
  }

  // Tracker residual ERG goes to the fee recipient.
  val trackerResidual = OUTPUTS(8)
  val trackerResidualValid =
    blake2b256(trackerResidual.propositionBytes) == feeRecipientHash &&
    trackerResidual.value == tracker.value && trackerResidual.tokens.size == 0

  sigmaProp(actionInputValid && actionNftValid && inputCountValid && feeInputNotPermit &&
    trackerValid && permitsValid && quorumValid && burnValid && actionCustodyValid && trackerResidualValid)
}

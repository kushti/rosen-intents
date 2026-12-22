// AdmitOperator: fill one empty operator slot and issue its permit.
//
// TOKENS
//   Action tokens(0): AdmitOperator action NFT, preserved in the action output.
//   Tracker tokens(0): pool NFT written to permit R5; tokens(2): operator token,
//     decremented by one. Permit tokens(0): that operator token, amount 1;
//     tokens(1): exactly operatorRsnStake RSN from the permit-funding input.
//   The permit also receives PERMIT_MIN_NANOERG + operatorErgStake nanoERG.
//
// REGISTERS
//   Tracker R4=eight key slots, R5=dispute AVL tree, R6=[formedCount,quorum,
//     votingPeriod,operatorRsnStake,operatorErgStake], R7=fee recipient hash,
//     R8=RSN token id, R9=[operatorTokenId,disputeTokenId]. Output changes only
//     R4 at the admitted slot, R6 formedCount, and the operator-token balance;
//     the final admission removes the empty operator-token entry.
//   Permit R4=new 33-byte operator key, R5=pool NFT, R6=admitted slot index,
//     R7=permit output creation height. No permit registers exist before this action.
//
// TRANSACTIONS
//   Inputs: 0 tracker; 2 this action. Input 1 supplies permit ERG/RSN funding
//     but is not read directly by this script.
//   Data-inputs: none. Every existing operator and the new key signs the tx.
//   Outputs: 0 recreated tracker selected by var 12; 1 new permit selected by
//     var 3; 2 recreated action. Tracker value and all unlisted registers/tokens
//     are preserved.
//   Context vars: 0=actionCode*10+selfOutputIndex (not read here); 1=empty key-slot
//     index; 2=new 33-byte operator key; 3=permit output; 12=tracker output.
{
  val actionInputValid = INPUTS(2).id == SELF.id
  val actionNftValid = SELF.tokens.size == 1 && SELF.tokens(0)._1 == %%ADMIT_OPERATOR_ACTION_NFT%% && SELF.tokens(0)._2 == 1L
  val actionOut = OUTPUTS(2)
  val actionPreserved =
    actionOut.propositionBytes == SELF.propositionBytes &&
    actionOut.value >= SELF.value && actionOut.tokens == SELF.tokens

  val tracker = INPUTS(0)
  val poolNft = tracker.tokens(0)._1
  val operatorTokenId = tracker.tokens(2)._1
  val rsnTokenId = tracker.R8[Coll[Byte]].get
  val params = tracker.R6[Coll[Long]].get
  val formedCount = params(0)
  val operatorRsnStake = params(3)
  val operatorErgStake = params(4)
  val keys = tracker.R4[Coll[Coll[Byte]]].get
  val operatorIndex = getVar[Byte](1).get.toInt
  val newKey = getVar[Coll[Byte]](2).get
  val permitOut = OUTPUTS(getVar[Byte](3).get)
  val trackerOut = OUTPUTS(getVar[Byte](12).get)

  // Fill an empty slot with a unique 33-byte key approved by current and new operators.
  val keyValid = newKey.size == 33 && keys(operatorIndex).size == 0 &&
    keys.forall({ (key: Coll[Byte]) => key != newKey })
  val existingKeys = keys.filter({ (key: Coll[Byte]) => key.size > 0 })
  val operatorsApproved = existingKeys.fold(sigmaProp(true), { (approved: SigmaProp, key: Coll[Byte]) =>
    approved && proveDlog(decodePoint(key))
  })

  // The permit receives exact stake, one operator token, and owner/pool/index/height registers.
  val requiredPermitValue = %%PERMIT_MIN_NANOERG%% + operatorErgStake
  val permitValid =
    blake2b256(permitOut.propositionBytes) == %%PERMIT_SCRIPT_HASH%% &&
    permitOut.value == requiredPermitValue &&
    permitOut.tokens == Coll((operatorTokenId, 1L), (rsnTokenId, operatorRsnStake)) &&
    permitOut.R4[Coll[Byte]].get == newKey &&
    permitOut.R5[Coll[Byte]].get == poolNft &&
    permitOut.R6[Long].get == operatorIndex.toLong &&
    permitOut.R7[Long].get == permitOut.creationInfo._1.toLong

  // Move one operator token and update only the key slot and formed count.
  val remainingOperatorTokens = tracker.tokens(2)._2 - 1L
  val expectedTrackerTokens = if (remainingOperatorTokens == 0L) {
    Coll(tracker.tokens(0), tracker.tokens(1))
  } else {
    tracker.tokens.updated(2, (operatorTokenId, remainingOperatorTokens))
  }
  val trackerValid =
    trackerOut.propositionBytes == tracker.propositionBytes &&
    trackerOut.value == tracker.value &&
    trackerOut.tokens == expectedTrackerTokens &&
    trackerOut.R4[Coll[Coll[Byte]]].get == keys.updated(operatorIndex, newKey) &&
    trackerOut.R5[AvlTree].get == tracker.R5[AvlTree].get &&
    trackerOut.R6[Coll[Long]].get == params.updated(0, formedCount + 1L) &&
    trackerOut.R7[Coll[Byte]].get == tracker.R7[Coll[Byte]].get &&
    trackerOut.R8[Coll[Byte]].get == rsnTokenId &&
    trackerOut.R9[Coll[Coll[Byte]]].get == tracker.R9[Coll[Coll[Byte]]].get

  sigmaProp(actionInputValid && actionNftValid && actionPreserved && formedCount < 8L && keyValid && permitValid && trackerValid) &&
  operatorsApproved && proveDlog(decodePoint(newKey))
}

// OperatorExit: return collateral and clear one operator slot before formation.
//
// TOKENS
//   Action tokens(0): OperatorExit action NFT, preserved in the action output.
//   Tracker tokens(0): pool NFT authenticating the permit; tokens(2): operator
//     token, incremented by one when the permit is destroyed.
//   Permit tokens(0): operator token returned to the tracker; tokens(1): RSN,
//     paid with all permit ERG to the owner's output.
//
// REGISTERS
//   Permit R4=owner key, R5=pool NFT, R6=operator index; R7 creation height is
//     not read by this action.
//   Tracker R4=eight key slots, R5=dispute AVL tree, R6=[formedCount,quorum,
//     votingPeriod,operatorRsnStake,operatorErgStake], R7=fee recipient hash,
//     R8=RSN token id, R9=[operatorTokenId,disputeTokenId]. Output clears the
//     owner's R4 slot, decrements R6 formedCount, and preserves all other fields.
//
// TRANSACTIONS
//   Inputs: 0 pre-formation tracker; 1 permit; 2 this action.
//   Data-inputs: none. Every current operator, including the owner, signs.
//   Outputs: var 0 low digit recreated action; var 3 owner collateral output;
//     var 12 recreated tracker. Owner output has all permit ERG and only its RSN.
//   Context vars: 0=actionCode*10+actionOutputIndex; 3=owner output;
//     12=tracker output. No other context vars are read.
{
  val v = getVar[Byte](0).get
  val action = v / 10
  val operatorExit = 3
  val actionOut = OUTPUTS(v % 10)
  val actionPreserved =
    action == operatorExit && INPUTS(2).id == SELF.id &&
    actionOut.propositionBytes == SELF.propositionBytes &&
    actionOut.value >= SELF.value && actionOut.tokens == SELF.tokens

  val tracker = INPUTS(0)
  val permit = INPUTS(1)
  val ownerKey = permit.R4[Coll[Byte]].get
  val index = permit.R6[Long].get.toInt
  val ownerOut = OUTPUTS(getVar[Byte](3).get)
  val poolNft = tracker.tokens(0)._1
  val operatorTokenId = tracker.tokens(2)._1
  val rsnTokenId = tracker.R8[Coll[Byte]].get
  val params = tracker.R6[Coll[Long]].get
  val formedCount = params(0)
  val operatorRsnStake = params(3)
  val operatorErgStake = params(4)
  val keys = tracker.R4[Coll[Coll[Byte]]].get
  val trackerOut = OUTPUTS(getVar[Byte](12).get)

  // Authenticate the pre-formation tracker and exact permit stake/key/index.
  val requiredPermitValue = %%PERMIT_MIN_NANOERG%% + operatorErgStake
  val permitValid =
    blake2b256(tracker.propositionBytes) == %%TRACKER_SCRIPT_HASH%% &&
    blake2b256(permit.propositionBytes) == %%PERMIT_SCRIPT_HASH%% &&
    permit.R5[Coll[Byte]].get == poolNft && keys(index) == ownerKey &&
    permit.tokens == Coll((operatorTokenId, 1L), (rsnTokenId, operatorRsnStake)) &&
    permit.value == requiredPermitValue

  // Return the operator token, clear the slot, decrement formed count, and
  // preserve every other tracker field.
  val trackerValid =
    trackerOut.propositionBytes == tracker.propositionBytes &&
    trackerOut.value == tracker.value &&
    trackerOut.tokens == tracker.tokens.updated(2, (operatorTokenId, tracker.tokens(2)._2 + 1L)) &&
    trackerOut.R4[Coll[Coll[Byte]]].get == keys.updated(index, Coll[Byte]()) &&
    trackerOut.R5[AvlTree].get == tracker.R5[AvlTree].get &&
    trackerOut.R6[Coll[Long]].get == params.updated(0, formedCount - 1L) &&
    trackerOut.R7[Coll[Byte]].get == tracker.R7[Coll[Byte]].get &&
    trackerOut.R8[Coll[Byte]].get == rsnTokenId &&
    trackerOut.R9[Coll[Coll[Byte]]].get == tracker.R9[Coll[Coll[Byte]]].get

  // Pay the permit ERG/RSN to the owner; the operator token stays in the tracker.
  val ownerValid =
    ownerOut.propositionBytes == proveDlog(decodePoint(ownerKey)).propBytes &&
    ownerOut.value == permit.value && ownerOut.tokens == Coll((rsnTokenId, operatorRsnStake))

  // Every current operator, including the leaving owner, approves the exit.
  val existingKeys = keys.filter({ (key: Coll[Byte]) => key.size > 0 })
  val operatorsApproved = existingKeys.fold(sigmaProp(true), { (approved: SigmaProp, key: Coll[Byte]) =>
    approved && proveDlog(decodePoint(key))
  })

  sigmaProp(actionPreserved && formedCount < 8L && permitValid && trackerValid && ownerValid) &&
  operatorsApproved
}

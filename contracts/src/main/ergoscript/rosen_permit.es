// This box: Rosen operator permit. Vote is available after formation; Exit is
// available before formation.
//
// TOKENS
//   tokens(0): one operator token registered in tracker R9(0).
//   tokens(1): exactly operatorRsnStake RSN; paid to the owner on exit.
//   Permit ERG and tokens are preserved on Vote. Exit pays all ERG/RSN to the owner;
//     OperatorExit returns the operator token to the tracker.
//
// REGISTERS
//   R4: 33-byte owner key, checked against tracker R4(R6) and used for signature.
//   R5: pool NFT id.
//   R6: operator index 0..7.
//   R7: creation height, preserved on Vote and otherwise unused.
//   Tracker R4=operator keys, R6=pool parameters, R8=RSN id,
//     R9=[operatorTokenId,disputeTokenId]. Dispute R7(0)=pool NFT and
//     tokens(0)=dispute token identified by tracker R9(1).
//
// VOTE (code 0)
//   Inputs: 0 pending dispute; 1 this permit.
//   Data-input 0: formed pool tracker identified by permit R5.
//   Outputs: var 0 low digit recreated permit; the dispute's Vote action selects the recreated dispute.
//     Permit value, tokens, script, and R4-R7 are preserved exactly.
//   Context vars: 0=actionCode*10+permitOutputIndex. The dispute's Vote action additionally uses its
//     vars 1=vote slot and 2=eventDigest; they are not read by this script.
//
// EXIT (code 1)
//   Inputs: 0 pre-formation tracker; 1 this permit; 2 OperatorExit action box
//     (validated by that action, not read directly here).
//   Data-inputs: none.
//   Outputs: var 3 owner output with all permit ERG and only the RSN amount;
//     OperatorExit selects the recreated tracker and its action output.
//   Context vars: 0=actionCode*10+unusedOutputIndex; 3=owner output. The owner
//     signs, tracker R6 formedCount must be below 8, and R4/R6 must register
//     this permit's key and index.
{
  val ownerKey = SELF.R4[Coll[Byte]].get
  val poolNft = SELF.R5[Coll[Byte]].get
  val operatorIndex = SELF.R6[Long].get.toInt
  val actionSelector = getVar[Byte](0).get
  val action = actionSelector / 10

  if (action == 0) {
    // Vote: The registered owner signs one vote and preserves the permit exactly.
    val dispute = INPUTS(0)
    val tracker = CONTEXT.dataInputs(0)
    val permitOut = OUTPUTS(actionSelector % 10)
    val counterpartsValid =
      INPUTS(1).id == SELF.id &&
      blake2b256(dispute.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
      tracker.tokens(0)._1 == poolNft && tracker.R6[Coll[Long]].get(0) == 8L &&
      dispute.R7[Coll[Coll[Byte]]].get(0) == poolNft &&
      dispute.tokens(0)._1 == tracker.R9[Coll[Coll[Byte]]].get(1) &&
      tracker.R4[Coll[Coll[Byte]]].get(operatorIndex) == ownerKey
    val selfPreserved =
      permitOut.propositionBytes == SELF.propositionBytes &&
      permitOut.value == SELF.value && permitOut.tokens == SELF.tokens &&
      permitOut.R4[Coll[Byte]].get == ownerKey &&
      permitOut.R5[Coll[Byte]].get == poolNft &&
      permitOut.R6[Long].get == SELF.R6[Long].get &&
      permitOut.R7[Long].get == SELF.R7[Long].get
    sigmaProp(counterpartsValid && selfPreserved && proveDlog(decodePoint(ownerKey)))
  } else if (action == 1) {
    // Exit: Before formation, destroy the permit and pay only its RSN collateral to
    // the owner; OperatorExit returns the operator token and updates the tracker.
    val tracker = INPUTS(0)
    val ownerOut = OUTPUTS(getVar[Byte](3).get)
    val trackerParams = tracker.R6[Coll[Long]].get
    val counterpartsValid =
      INPUTS(1).id == SELF.id &&
      tracker.tokens(0)._1 == poolNft && trackerParams(0) < 8L &&
      tracker.R4[Coll[Coll[Byte]]].get(operatorIndex) == ownerKey
    val ownerValid =
      ownerOut.propositionBytes == proveDlog(decodePoint(ownerKey)).propBytes &&
      ownerOut.value == SELF.value && ownerOut.tokens == Coll((tracker.R8[Coll[Byte]].get, SELF.tokens(1)._2))
    sigmaProp(counterpartsValid && ownerValid && proveDlog(decodePoint(ownerKey)))
  } else {
    sigmaProp(false)
  }
}

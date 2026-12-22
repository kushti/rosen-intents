// This box: Rosen operator permit. Vote is the normal spend path; the guarded
// dissolve branch lets a 5-of-8 DissolvePool action spend every permit and
// return its RSN stake to the owner key.
//
// TOKENS
//   tokens(0): one operator token registered in tracker R9(0), burned on dissolve.
//   tokens(1): exactly operatorRsnStake RSN, returned to the owner on dissolve.
//   Permit ERG, tokens, and registers are preserved on Vote.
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
// VOTE (code 0; every other action code is rejected)
//   Inputs: 0 pending dispute; 1 this permit.
//   Data-input 0: formed pool tracker identified by permit R5.
//   Outputs: var 0 low digit recreated permit; the dispute's Vote action selects the recreated dispute.
//     Permit value, tokens, script, and R4-R7 are preserved exactly.
//   Context vars: 0=actionCode*10+permitOutputIndex. The dispute's Vote action additionally uses its
//     vars 1=vote slot and 2=eventDigest; they are not read by this script.
//
// DISSOLVE (no action code; selected by the dissolve action box at INPUTS(2))
//   The dissolve action contract validates the tracker, all eight permits,
//   quorum signatures, owner refunds, and token burns. This branch only checks
//   that INPUTS(2) carries the dissolve action NFT, guarded so a normal two-input
//   Vote never reads INPUTS(2) or tokens.
{
  val ownerKey = SELF.R4[Coll[Byte]].get
  val poolNft = SELF.R5[Coll[Byte]].get
  val operatorIndex = SELF.R6[Long].get.toInt
  val dissolveAction = INPUTS.size > 2 && INPUTS(2).tokens.size > 0 &&
    INPUTS(2).tokens(0)._1 == %%DISSOLVE_ACTION_NFT%%

  if (dissolveAction) {
    sigmaProp(true)
  } else {
    val actionSelector = getVar[Byte](0).get
    val action = actionSelector / 10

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
    sigmaProp(action == 0 && counterpartsValid && selfPreserved && proveDlog(decodePoint(ownerKey)))
  }
}

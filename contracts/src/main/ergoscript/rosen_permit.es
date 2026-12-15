// This box: Rosen operator permit. Admission is irreversible; Vote is the only
// spend path and is available after formation.
//
// TOKENS
//   tokens(0): one operator token registered in tracker R9(0).
//   tokens(1): exactly operatorRsnStake RSN, locked for the permit's lifetime.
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
{
  val ownerKey = SELF.R4[Coll[Byte]].get
  val poolNft = SELF.R5[Coll[Byte]].get
  val operatorIndex = SELF.R6[Long].get.toInt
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

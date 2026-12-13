// TopUp: add ERG to the pool tracker without changing its state.
//
// TOKENS
//   Action tokens(0): TopUp action NFT, preserved in the action output.
//   Tracker tokens(0): pool NFT; tokens(1): dispute tokens; tokens(2): operator
//     tokens. The complete token collection is preserved exactly.
//
// REGISTERS
//   Tracker R4=eight operator-key slots, R5=dispute AVL tree, R6=[formedCount,
//     quorum,votingPeriod,operatorRsnStake,operatorErgStake], R7=fee recipient
//     hash, R8=RSN token id, R9=[operatorTokenId,disputeTokenId]. Every register
//     is preserved; only tracker ERG increases.
//
// TRANSACTIONS
//   Inputs: 0 tracker; 2 this action. Additional ERG may come from any input.
//   Data-inputs: none. This action is permissionless.
//   Outputs: var 12 recreated tracker. The core preserves the action box.
//   Context vars: 0=actionCode*10+selfOutputIndex (not read here); 12=tracker output.
{
  val actionInputValid = INPUTS(2).id == SELF.id

  val tracker = INPUTS(0)
  val trackerOut = OUTPUTS(getVar[Byte](12).get)

  // Add ERG while preserving the tracker script, every token, and every register.
  val trackerValid =
    trackerOut.propositionBytes == tracker.propositionBytes &&
    trackerOut.value > tracker.value && trackerOut.tokens == tracker.tokens &&
    trackerOut.R4[Coll[Coll[Byte]]].get == tracker.R4[Coll[Coll[Byte]]].get &&
    trackerOut.R5[AvlTree].get == tracker.R5[AvlTree].get &&
    trackerOut.R6[Coll[Long]].get == tracker.R6[Coll[Long]].get &&
    trackerOut.R7[Coll[Byte]].get == tracker.R7[Coll[Byte]].get &&
    trackerOut.R8[Coll[Byte]].get == tracker.R8[Coll[Byte]].get &&
    trackerOut.R9[Coll[Coll[Byte]]].get == tracker.R9[Coll[Coll[Byte]]].get

  sigmaProp(actionInputValid && trackerValid)
}

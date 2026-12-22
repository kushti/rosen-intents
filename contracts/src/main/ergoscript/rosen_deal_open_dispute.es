// OpenDispute: open a source or destination dispute atomically with the pool's
// CreateDispute transition.
//
// TOKENS
//   Action tokens(0): OpenDispute action NFT, preserved in the action output.
//   Deal tokens(0): deal token; tokens(1): reserved collateral; both preserved.
//   Vault tokens(0): vault NFT; tokens(2): deal-token id authenticating lineage.
//   Tracker tokens(0): selected source/destination pool NFT; tokens(1): dispute
//     token, decremented by one. New dispute tokens(0): that dispute token,
//     amount 1. Exactly DISPUTE_MIN_NANOERG moves from deal to dispute.
//
// REGISTERS
//   Deal R4=dealId, R5=backup hash, R6=[vaultId,sourcePoolId,destinationPoolId,
//     attestationPoolId,uiRecipientHash], R7=[nonce,payout,commitHeight,status,
//     serviceDeadline,maxDisputeNanoErg,flags], R8=first origin deal id or empty.
//     Output changes only R7 flags, assigns first R8, and deducts dispute ERG.
//   Tracker R4=operator keys, R5=dispute AVL tree, R6=[formedCount,quorum,
//     votingPeriod,operatorRsnStake,operatorErgStake], R7=fee recipient hash,
//     R8=RSN id, R9=[operatorTokenId,disputeTokenId]. R5 changes only by a valid
//     insert; all other registers are preserved.
//   New dispute R4=origin deal id, R5=vaultId||nonce, R6=[HEIGHT,
//     HEIGHT+votingPeriod,reportKind,PENDING,0], R7=[poolId,dealId], R8=eight
//     empty vote slots, R9=empty event digest.
//
// TRANSACTIONS
//   Inputs: 0 deal; 2 this action; 3 selected formed pool tracker. Input 1 is
//     not read; conventionally it is the fee/change funding input, keeping the
//     action box at the common INPUTS(2) position. Data-input 0 is the vault
//     authenticating deal-token lineage.
//   Outputs: 0 recreated deal selected by var 6; 1 recreated tracker selected
//     by var 12; 2 new dispute selected by var 2; 3 recreated action.
//   Context vars: 0=actionCode*10+selfOutputIndex (not read here); 1=report kind
//     (0 source, 1 destination); 2=dispute output; 3=AVL proof; 4=tree mode
//     (0 insert, 1 lookup of an existing shared-pool entry); 6=deal output;
//     12=tracker output. No other context vars are read.
{
  val actionInputValid = INPUTS(2).id == SELF.id
  val actionNftValid = SELF.tokens.size == 1 && SELF.tokens(0)._1 == %%OPEN_DISPUTE_ACTION_NFT%% && SELF.tokens(0)._2 == 1L
  val actionOut = OUTPUTS(3)
  val actionPreserved =
    actionOut.propositionBytes == SELF.propositionBytes &&
    actionOut.value >= SELF.value && actionOut.tokens == SELF.tokens

  val deal = INPUTS(0)
  val dealId = deal.R4[Coll[Byte]].get
  val dealRefs = deal.R6[Coll[Coll[Byte]]].get
  val dealNumbers = deal.R7[Coll[Long]].get
  val reportKind = getVar[Byte](1).get.toLong
  val sourceKind = 0L
  val destinationKind = 1L
  val sourcePoolId = dealRefs(1)
  val destinationPoolId = dealRefs(2)
  val selectedPoolId = if (reportKind == sourceKind) sourcePoolId else destinationPoolId
  val tracker = INPUTS(3)
  val trackerParams = tracker.R6[Coll[Long]].get
  val vault = CONTEXT.dataInputs(0)
  val origin = if (deal.R8[Coll[Byte]].get.size == 0) deal.id else deal.R8[Coll[Byte]].get
  val disputeOut = OUTPUTS(getVar[Byte](2).get)
  val dealOut = OUTPUTS(getVar[Byte](6).get)
  val trackerOut = OUTPUTS(getVar[Byte](12).get)
  val treeMode = getVar[Byte](4).get
  val proof = getVar[Coll[Byte]](3).get

  // Authenticate the deal core, formed pool tracker, vault lineage, and pool role.
  val counterpartsValid =
    blake2b256(deal.propositionBytes) == %%DEAL_SCRIPT_HASH%% &&
    blake2b256(tracker.propositionBytes) == %%TRACKER_SCRIPT_HASH%% &&
    trackerParams(0) == 8L && trackerParams(1) == 5L && trackerParams(2) == 180L &&
    tracker.tokens(0)._1 == selectedPoolId &&
    vault.tokens(0)._1 == dealRefs(0) && vault.tokens(2)._1 == deal.tokens(0)._1 &&
    (reportKind == sourceKind || reportKind == destinationKind)

  // Kind 0 requires ACTIVE and the source dispute window; kind 1 requires
  // USER_PAID before the service deadline. The selected flag must be unset.
  val stateAndTimingValid = if (reportKind == sourceKind) {
    dealNumbers(3) == 0L && dealNumbers(6) % 2L == 0L &&
    HEIGHT >= dealNumbers(2) + 120L && HEIGHT <= dealNumbers(2) + 360L
  } else {
    dealNumbers(3) == 1L && dealNumbers(6) < 2L && HEIGHT <= dealNumbers(4)
  }
  val flag = if (reportKind == sourceKind) 1L else 2L

  // Move exactly DISPUTE_MIN_NANOERG, set the selected flag and first origin id,
  // and preserve collateral, terms, state, and deadline.
  val dealOutValid =
    dealOut.propositionBytes == deal.propositionBytes &&
    dealOut.value == deal.value - %%DISPUTE_MIN_NANOERG%% &&
    dealOut.tokens == deal.tokens &&
    dealOut.R4[Coll[Byte]].get == dealId &&
    dealOut.R5[Coll[Byte]].get == deal.R5[Coll[Byte]].get &&
    dealOut.R6[Coll[Coll[Byte]]].get == dealRefs &&
    dealOut.R7[Coll[Long]].get == dealNumbers.updated(6, dealNumbers(6) + flag) &&
    dealOut.R8[Coll[Byte]].get == origin

  // Create one PENDING dispute with the same origin/key, exact funding, voting
  // deadline, empty votes, and empty result digest. CreateDispute performs the AVL transition.
  val disputeValid =
    blake2b256(disputeOut.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
    disputeOut.value == %%DISPUTE_MIN_NANOERG%% &&
    disputeOut.tokens == Coll((tracker.tokens(1)._1, 1L)) &&
    disputeOut.R4[Coll[Byte]].get == origin &&
    disputeOut.R5[Coll[Byte]].get == dealRefs(0) ++ longToByteArray(dealNumbers(0)) &&
    disputeOut.R6[Coll[Long]].get == Coll(HEIGHT.toLong, HEIGHT.toLong + 180L, reportKind, 0L, 0L) &&
    disputeOut.R7[Coll[Coll[Byte]]].get == Coll(tracker.tokens(0)._1, dealId) &&
    disputeOut.R8[Coll[Coll[Byte]]].get == Coll(
      Coll[Byte](), Coll[Byte](), Coll[Byte](), Coll[Byte](),
      Coll[Byte](), Coll[Byte](), Coll[Byte](), Coll[Byte]()
    ) &&
    disputeOut.R9[Coll[Byte]].get.size == 0

  // CreateDispute inserts the first origin or proves the existing shared-pool entry.
  val inputTree = tracker.R5[AvlTree].get
  val outputTree = trackerOut.R5[AvlTree].get
  val dealKey = dealRefs(0) ++ longToByteArray(dealNumbers(0))
  val treeValid = if (treeMode == 0) {
    outputTree == inputTree.insert(Coll((dealKey, origin)), proof).get
  } else if (treeMode == 1) {
    inputTree.get(dealKey, proof).get == origin && outputTree == inputTree
  } else {
    false
  }
  val trackerValid =
    trackerOut.propositionBytes == tracker.propositionBytes &&
    trackerOut.value == tracker.value &&
    trackerOut.tokens == tracker.tokens.updated(1, (tracker.tokens(1)._1, tracker.tokens(1)._2 - 1L)) &&
    trackerOut.R4[Coll[Coll[Byte]]].get == tracker.R4[Coll[Coll[Byte]]].get &&
    trackerOut.R6[Coll[Long]].get == trackerParams &&
    trackerOut.R7[Coll[Byte]].get == tracker.R7[Coll[Byte]].get &&
    trackerOut.R8[Coll[Byte]].get == tracker.R8[Coll[Byte]].get &&
    trackerOut.R9[Coll[Coll[Byte]]].get == tracker.R9[Coll[Coll[Byte]]].get

  sigmaProp(actionInputValid && actionNftValid && actionPreserved && counterpartsValid && stateAndTimingValid && dealOutValid && disputeValid && treeValid && trackerValid)
}

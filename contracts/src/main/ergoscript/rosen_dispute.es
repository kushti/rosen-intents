// This box: Rosen dispute. R0-R4 implement voting, finalization, deal-linked
// consumption, and delayed burn.
//
// TOKENS
//   tokens(0): one dispute token issued by tracker tokens(1). Voting and
//     finalization preserve it; R3 returns it with all dispute ERG to the
//     tracker; R4 burns it by requiring tokenless outputs.
//   Permit tokens(0): operator token identified by tracker R9(0).
//   Tracker tokens(0): pool NFT matching dispute R7(0).
//
// REGISTERS
//   R4: origin deal box id shared by all disputes for the deal.
//   R5: vaultId||nonce, the deal's 40-byte pool-tree key.
//   R6: [createdHeight, votingDeadline, reportKind, result, finalHeight];
//     reportKind 0=source/1=destination, result 0=PENDING/1=PAID/2=NOT_PAID.
//   R7: [poolId, dealId].
//   R8: eight vote slots, each empty or a 32-byte event digest.
//   R9: empty unless PAID, then the winning event digest.
//   Tracker R4=operator keys, R6=pool parameters, R9=[operatorTokenId,
//     disputeTokenId]. Permit R4=owner key, R5=pool NFT, R6=operator index.
//   Deal R4=dealId, R6(0)=vaultId, R7(0)=nonce, R8=origin deal id.
//
// CONTEXT VAR 0 (every action): Byte actionCode*10 + disputeOutputIndex.
// R0-R2 recreate the dispute at the low-digit output. R3/R4 destroy it and use
// only the action code. Each input has its own context extension.
//
// R0 VOTE (code 0)
//   Inputs: 0 PENDING dispute; 1 operator permit.
//   Data-input 0: formed pool tracker matching R7(0) and R9 token ids.
//   Outputs: var 0 recreated dispute and var 0 on the permit input recreated
//     permit. Value/tokens and R4-R7/R9 are preserved; only R8(index) changes.
//   Vars: 1=previously empty vote-slot index; 2=32-byte event digest.
//     HEIGHT<=votingDeadline and the permit owner signs through P0.
//
// R1 FINALIZE PAID (code 1)
//   Inputs: 0 PENDING dispute. Data-inputs: none. Permissionless.
//   Output: var 0 recreated dispute with unchanged value/tokens, R4/R5/R7/R8,
//     R6 result=PAID and finalHeight=HEIGHT, and R9=winning digest.
//   Var 1: 32-byte digest occurring in at least five R8 slots.
//
// R2 FINALIZE NOT_PAID (code 2)
//   Inputs: 0 PENDING dispute after votingDeadline. Data-inputs: none.
//   Output: var 0 recreated dispute with unchanged value/tokens, R4/R5/R7/R8,
//     R6 result=NOT_PAID and finalHeight=HEIGHT, and empty R9.
//   No additional context vars; every non-empty R8 candidate must have fewer
//     than five votes.
//
// R3 CONSUME REPORT (code 3)
//   Inputs: SourceReport layout 0 deal, or merge layout 0 vault and 1 deal;
//     2 deal action; 3 pool tracker; 4 this finalized dispute.
//   Data-inputs: none. The action NFT selects required report kind/result.
//   Outputs: var 1 recreated tracker receiving dispute ERG and one token;
//     other outputs belong to the deal action. Tracker R4-R9 are preserved.
//   Vars: 1=tracker output. Dispute R4/R5/R7 must match deal origin/key/refs;
//     R8/R9 are not read by R3.
//
// R4 BURN (code 4)
//   Inputs: 0 dispute in any non-terminal state. Data-inputs: none.
//   Outputs: arbitrary tokenless outputs after createdHeight+788400 blocks;
//     dispute ERG is released and the dispute token is burned.
//   Only R6 createdHeight is read; no additional context vars are used.
{
  val disputeTokenId = SELF.tokens(0)._1
  val originDealBoxId = SELF.R4[Coll[Byte]].get
  val dealKey = SELF.R5[Coll[Byte]].get
  val numbers = SELF.R6[Coll[Long]].get
  val createdHeight = numbers(0)
  val votingDeadline = numbers(1)
  val reportKind = numbers(2)
  val result = numbers(3)
  val refs = SELF.R7[Coll[Coll[Byte]]].get
  val votes = SELF.R8[Coll[Coll[Byte]]].get
  val v = getVar[Byte](0).get
  val action = v / 10
  val disputeOut = OUTPUTS(v % 10)

  if (action == 0) {
    // R0: Before the deadline, a registered permit writes one 32-byte digest into
    // its previously empty slot. P0 authenticates the owner signature and permit.
    val permit = INPUTS(1)
    val tracker = CONTEXT.dataInputs(0)
    val index = getVar[Byte](1).get.toInt
    val digest = getVar[Coll[Byte]](2).get
    val permitValid =
      permit.tokens(0)._1 == tracker.R9[Coll[Coll[Byte]]].get(0) &&
      permit.R5[Coll[Byte]].get == refs(0) && permit.R6[Long].get == index.toLong &&
      tracker.tokens(0)._1 == refs(0) && tracker.R6[Coll[Long]].get(0) == 8L &&
      tracker.R4[Coll[Coll[Byte]]].get(index) == permit.R4[Coll[Byte]].get &&
      disputeTokenId == tracker.R9[Coll[Coll[Byte]]].get(1)
    val disputeValid =
      INPUTS(0).id == SELF.id && result == 0L && HEIGHT <= votingDeadline &&
      votes(index).size == 0 && digest.size == 32 &&
      disputeOut.propositionBytes == SELF.propositionBytes &&
      disputeOut.value == SELF.value && disputeOut.tokens == SELF.tokens &&
      disputeOut.R4[Coll[Byte]].get == originDealBoxId &&
      disputeOut.R5[Coll[Byte]].get == dealKey &&
      disputeOut.R6[Coll[Long]].get == numbers &&
      disputeOut.R7[Coll[Coll[Byte]]].get == refs &&
      disputeOut.R8[Coll[Coll[Byte]]].get == votes.updated(index, digest) &&
      disputeOut.R9[Coll[Byte]].get.size == 0
    sigmaProp(permitValid && disputeValid)
  } else if (action == 1) {
    // R1: Finalize PAID for one digest with at least five identical votes.
    val digest = getVar[Coll[Byte]](1).get
    val quorum = votes.filter({ (vote: Coll[Byte]) => vote == digest }).size >= 5
    val disputeValid =
      INPUTS(0).id == SELF.id && result == 0L && digest.size == 32 && quorum &&
      disputeOut.propositionBytes == SELF.propositionBytes &&
      disputeOut.value == SELF.value && disputeOut.tokens == SELF.tokens &&
      disputeOut.R4[Coll[Byte]].get == originDealBoxId &&
      disputeOut.R5[Coll[Byte]].get == dealKey &&
      disputeOut.R6[Coll[Long]].get == Coll(createdHeight, votingDeadline, reportKind, 1L, HEIGHT.toLong) &&
      disputeOut.R7[Coll[Coll[Byte]]].get == refs &&
      disputeOut.R8[Coll[Coll[Byte]]].get == votes &&
      disputeOut.R9[Coll[Byte]].get == digest
    sigmaProp(disputeValid)
  } else if (action == 2) {
    // R2: After the deadline, finalize NOT_PAID only when no candidate has quorum.
    val noQuorum = votes.forall({ (candidate: Coll[Byte]) =>
      candidate.size == 0 || votes.filter({ (vote: Coll[Byte]) => vote == candidate }).size < 5
    })
    val disputeValid =
      INPUTS(0).id == SELF.id && result == 0L && HEIGHT > votingDeadline && noQuorum &&
      disputeOut.propositionBytes == SELF.propositionBytes &&
      disputeOut.value == SELF.value && disputeOut.tokens == SELF.tokens &&
      disputeOut.R4[Coll[Byte]].get == originDealBoxId &&
      disputeOut.R5[Coll[Byte]].get == dealKey &&
      disputeOut.R6[Coll[Long]].get == Coll(createdHeight, votingDeadline, reportKind, 2L, HEIGHT.toLong) &&
      disputeOut.R7[Coll[Coll[Byte]]].get == refs &&
      disputeOut.R8[Coll[Coll[Byte]]].get == votes &&
      disputeOut.R9[Coll[Byte]].get.size == 0
    sigmaProp(disputeValid)
  } else if (action == 3) {
    // R3: Destroy the finalized report only with the matching deal action.
    val actionNft = INPUTS(2).tokens(0)._1
    val expectedKind = if (actionNft == %%SOURCE_REPORT_ACTION_NFT%% || actionNft == %%NO_DEAL_MERGE_ACTION_NFT%%) 0L else 1L
    val expectedResult = if (actionNft == %%SOURCE_REPORT_ACTION_NFT%% || actionNft == %%SERVICE_MERGE_ACTION_NFT%%) 1L else 2L
    val actionValid = actionNft == %%SOURCE_REPORT_ACTION_NFT%% || actionNft == %%NO_DEAL_MERGE_ACTION_NFT%% ||
      actionNft == %%SERVICE_MERGE_ACTION_NFT%% || actionNft == %%USER_PAYOUT_ACTION_NFT%%
    val dealIndex = if (actionNft == %%SOURCE_REPORT_ACTION_NFT%%) 0 else 1
    val deal = INPUTS(dealIndex)
    val dealRefs = deal.R6[Coll[Coll[Byte]]].get
    val tracker = INPUTS(3)
    val trackerOut = OUTPUTS(getVar[Byte](1).get)
    val reportValid = actionValid && reportKind == expectedKind && result == expectedResult &&
      tracker.tokens(0)._1 == refs(0) && disputeTokenId == tracker.R9[Coll[Coll[Byte]]].get(1) &&
      originDealBoxId == deal.R8[Coll[Byte]].get &&
      dealKey == dealRefs(0) ++ longToByteArray(deal.R7[Coll[Long]].get(0)) &&
      refs(1) == deal.R4[Coll[Byte]].get
    val trackerValid =
      trackerOut.propositionBytes == tracker.propositionBytes &&
      trackerOut.value == tracker.value + SELF.value &&
      trackerOut.tokens == tracker.tokens.updated(1, (disputeTokenId, tracker.tokens(1)._2 + 1L)) &&
      trackerOut.R4[Coll[Coll[Byte]]].get == tracker.R4[Coll[Coll[Byte]]].get &&
      trackerOut.R5[AvlTree].get == tracker.R5[AvlTree].get &&
      trackerOut.R6[Coll[Long]].get == tracker.R6[Coll[Long]].get &&
      trackerOut.R7[Coll[Byte]].get == tracker.R7[Coll[Byte]].get &&
      trackerOut.R8[Coll[Byte]].get == tracker.R8[Coll[Byte]].get &&
      trackerOut.R9[Coll[Coll[Byte]]].get == tracker.R9[Coll[Coll[Byte]]].get
    sigmaProp(INPUTS(4).id == SELF.id && reportValid && trackerValid)
  } else if (action == 4) {
    // R4: After three years, burn the dispute token and release all ERG. Outputs
    // carry no tokens, so the dispute token cannot be preserved or redirected.
    sigmaProp(
      HEIGHT > createdHeight + 788400L &&
      OUTPUTS.forall({ (out: Box) => out.tokens.size == 0 })
    )
  } else {
    sigmaProp(false)
  }
}

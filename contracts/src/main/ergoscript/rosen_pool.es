// This box: Rosen pool tracker core. It authenticates the action. For
// CloseDispute it also checks the returned pool state independently.
//
// TOKENS
//   tokens(0): pool NFT identifying the pool and its source/destination role.
//   tokens(1): dispute tokens, spent to create disputes and returned on CloseDispute.
//   tokens(2): operator tokens, held by permits after admission.
//   Action input tokens(0): action NFT authorizing the selected transition.
//
// REGISTERS
//   R4: eight operator-key slots; empty while forming or 33-byte keys.
//   R5: insert-only dispute AVL tree mapping vaultId||nonce to origin deal id.
//   R6: [formedCount, quorum=5, votingPeriod=180, operatorRsnStake,
//        operatorErgStake].
//   R7: pool fee recipient propositionBytes hash.
//   R8: RSN token id.
//   R9: [operatorTokenId, disputeTokenId].
//
// TRANSACTIONS
//   Action box is always INPUTS(2). AdmitOperator and DissolvePool bind this
//     tracker at INPUTS(0). CreateDispute and CloseDispute bind it at INPUTS(3),
//     alongside their deal/dispute inputs. For CloseDispute, INPUTS(4) is the
//     finalized dispute and pool var 1 selects the recreated tracker. The core
//     checks the action output except for DissolvePool, whose action script
//     recreates itself at OUTPUTS(9).
//   Context var 0: Byte actionCode*10 + actionOutputIndex (30 for DissolvePool,
//     where the core does not read the output digit).
//     The core uses the action code and output index; action-specific scripts
//     interpret their own variables.
//     0=AdmitOperator, 1=CreateDispute (OpenDispute NFT), 2=CloseDispute
//     (SourceReport/NoDealMerge/ServiceMerge/UserPayout NFT), 3=DissolvePool
//     (Dissolve action NFT). Each spent input has its own context extension.
{
  val actionSelector = getVar[Byte](0).get
  val action = actionSelector / 10
  val admitOperator = 0
  val createDispute = 1
  val closeDispute = 2
  val dissolvePool = 3
  val actionBox = INPUTS(2)
  val actionNft = actionBox.tokens(0)._1
  val tracker = if (action == createDispute || action == closeDispute) INPUTS(3) else INPUTS(0)

  val actionValid =
    if (action == admitOperator) {
      actionNft == %%ADMIT_OPERATOR_ACTION_NFT%%
    } else if (action == createDispute) {
      actionNft == %%OPEN_DISPUTE_ACTION_NFT%%
    } else if (action == closeDispute) {
      actionNft == %%SOURCE_REPORT_ACTION_NFT%% || actionNft == %%NO_DEAL_MERGE_ACTION_NFT%% ||
        actionNft == %%SERVICE_MERGE_ACTION_NFT%% || actionNft == %%USER_PAYOUT_ACTION_NFT%%
    } else if (action == dissolvePool) {
      actionNft == %%DISSOLVE_ACTION_NFT%%
    } else {
      false
    }

  // Bind the tracker and authenticate recreation; DissolvePool recreates its own action.
  val actionPreserved = if (action == dissolvePool) {
    true
  } else {
    val actionOut = OUTPUTS(actionSelector % 10)
    actionOut.propositionBytes == actionBox.propositionBytes &&
    actionOut.value >= actionBox.value && actionOut.tokens == actionBox.tokens
  }

  val closeDisputePreserved = if (action == closeDispute) {
    val dispute = INPUTS(4)
    val trackerOut = OUTPUTS(getVar[Byte](1).get)
    val disputeTokenId = SELF.tokens(1)._1
    val disputeRefs = dispute.R7[Coll[Coll[Byte]]].get
    val disputeValid =
      SELF.tokens(0)._2 == 1L &&
      blake2b256(dispute.propositionBytes) == %%DISPUTE_SCRIPT_HASH%% &&
      dispute.tokens.size == 1 && dispute.tokens(0)._1 == disputeTokenId && dispute.tokens(0)._2 == 1L &&
      disputeRefs.size == 2 && disputeRefs(0) == SELF.tokens(0)._1
    val trackerValid =
      trackerOut.propositionBytes == SELF.propositionBytes &&
      trackerOut.value == SELF.value + dispute.value &&
      trackerOut.tokens == SELF.tokens.updated(1, (disputeTokenId, SELF.tokens(1)._2 + 1L)) &&
      trackerOut.R4[Coll[Coll[Byte]]].get == SELF.R4[Coll[Coll[Byte]]].get &&
      trackerOut.R5[AvlTree].get == SELF.R5[AvlTree].get &&
      trackerOut.R6[Coll[Long]].get == SELF.R6[Coll[Long]].get &&
      trackerOut.R7[Coll[Byte]].get == SELF.R7[Coll[Byte]].get &&
      trackerOut.R8[Coll[Byte]].get == SELF.R8[Coll[Byte]].get &&
      trackerOut.R9[Coll[Coll[Byte]]].get == SELF.R9[Coll[Coll[Byte]]].get
    disputeValid && trackerValid
  } else {
    true
  }
  sigmaProp(tracker.id == SELF.id && actionValid && actionPreserved && closeDisputePreserved)
}

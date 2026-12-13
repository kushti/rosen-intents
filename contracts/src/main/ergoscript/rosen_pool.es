// This box: Rosen pool tracker core. It authenticates the action and preserves
// its box; action-specific contracts validate the specific transition.
//
// TOKENS
//   tokens(0): pool NFT identifying the pool and its source/destination role.
//   tokens(1): dispute tokens, spent to create disputes and returned on ConsumeReport.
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
//   Action box is always INPUTS(2). AdmitOperator, OperatorExit, and TopUp bind
//     this tracker at INPUTS(0). CreateDispute and ConsumeReport bind it at
//     INPUTS(3), alongside their deal/dispute inputs. The core reads no
//     data-inputs, registers, or tokens; it checks outputs for the recreated
//     action box while action scripts validate their transitions.
//   Context var 0: Byte actionCode*10 + selfOutputIndex. The core uses only
//     the action code; action-specific scripts interpret their own variables.
//     0=AdmitOperator, 1=CreateDispute (OpenDispute NFT), 2=ConsumeReport
//     (SourceReport/NoDealMerge/ServiceMerge/UserPayout NFT), 3=OperatorExit,
//     4=TopUp. Each spent input has its own context extension.
{
  val actionSelector = getVar[Byte](0).get
  val action = actionSelector / 10
  val admitOperator = 0
  val createDispute = 1
  val consumeReport = 2
  val operatorExit = 3
  val topUp = 4
  val actionBox = INPUTS(2)
  val actionNft = actionBox.tokens(0)._1
  val tracker = if (action == createDispute || action == consumeReport) INPUTS(3) else INPUTS(0)

  val actionValid =
    if (action == admitOperator) {
      actionNft == %%ADMIT_OPERATOR_ACTION_NFT%%
    } else if (action == createDispute) {
      actionNft == %%OPEN_DISPUTE_ACTION_NFT%%
    } else if (action == consumeReport) {
      actionNft == %%SOURCE_REPORT_ACTION_NFT%% || actionNft == %%NO_DEAL_MERGE_ACTION_NFT%% ||
        actionNft == %%SERVICE_MERGE_ACTION_NFT%% || actionNft == %%USER_PAYOUT_ACTION_NFT%%
    } else if (action == operatorExit) {
      actionNft == %%OPERATOR_EXIT_ACTION_NFT%%
    } else if (action == topUp) {
      actionNft == %%TOP_UP_ACTION_NFT%%
    } else {
      false
    }

  // Bind the tracker to its action-specific position and require one action NFT.
  val actionPreserved = OUTPUTS.exists({ (out: Box) =>
    out.propositionBytes == actionBox.propositionBytes &&
    out.value >= actionBox.value && out.tokens == actionBox.tokens
  })
  sigmaProp(tracker.id == SELF.id && actionValid && actionPreserved)
}

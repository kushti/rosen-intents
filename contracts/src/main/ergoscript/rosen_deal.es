// This box: Rosen deal core. It authenticates the action and preserves its box;
// the action contract validates the specific transition.
// The vault's TopUp, Freeze, AnnounceWithdrawal, and CompleteWithdrawal actions
// remain incomplete. Do not deploy.
//
// TOKENS
//   tokens(0): deal token issued from vault tokens(2), amount 1.
//   tokens(1): collateral reserved for this deal, amount payoutAmount.
//   Action input tokens(0): NFT selecting the action contract.
//
// REGISTERS
//   R4: dealId, the hash of the domain tag and canonical terms.
//   R5: backup recipient propositionBytes hash.
//   R6: [vaultId, sourcePoolId, destinationPoolId, attestationPoolId,
//        uiRecipientHash].
//   R7: [nonce, payoutAmount, commitHeight, status, serviceDeadline,
//        maxDisputeNanoErg, disputeFlags].
//   R8: first origin deal box id, empty at commit.
//
// TRANSACTIONS
//   SourceReport/OpenDispute: INPUTS(0) is this deal.
//   NoDealMerge/ServiceMerge/UserPayout: INPUTS(0) is vault and INPUTS(1) is
//     this deal. Every action has its persistent action box at INPUTS(2), with
//     optional tracker/dispute at INPUTS(3)/INPUTS(4). The core reads no
//     data-inputs and checks outputs for the recreated action box.
//   Context var 0: Byte actionCode*10 + actionOutputIndex. Each spent input
//     has its own extension; this core uses the action code and output index.
{
  val actionSelector = getVar[Byte](0).get
  val action = actionSelector / 10
  val sourceReport = 0
  val openDispute = 1
  val noDealMerge = 2
  val serviceMerge = 3
  val userPayout = 4
  val deal = if (action == sourceReport || action == openDispute) INPUTS(0) else INPUTS(1)
  val actionBox = INPUTS(2)
  val actionNft = actionBox.tokens(0)._1

  // Bind this deal to its expected position and select exactly one action NFT.
  val actionValid =
    if (action == sourceReport) {
      actionNft == %%SOURCE_REPORT_ACTION_NFT%%
    } else if (action == openDispute) {
      actionNft == %%OPEN_DISPUTE_ACTION_NFT%%
    } else if (action == noDealMerge) {
      actionNft == %%NO_DEAL_MERGE_ACTION_NFT%%
    } else if (action == serviceMerge) {
      actionNft == %%SERVICE_MERGE_ACTION_NFT%%
    } else if (action == userPayout) {
      actionNft == %%USER_PAYOUT_ACTION_NFT%%
    } else {
      false
    }

  // The action contract authenticates this deal and all transition outputs.
  val actionOut = OUTPUTS(actionSelector % 10)
  val actionPreserved =
    actionOut.propositionBytes == actionBox.propositionBytes &&
    actionOut.value >= actionBox.value && actionOut.tokens == actionBox.tokens
  sigmaProp(deal.id == SELF.id && actionValid && actionPreserved)
}

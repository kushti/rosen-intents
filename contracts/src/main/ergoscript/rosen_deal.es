// This box: Rosen deal core. It authenticates the action-NFT input; the action
// contract validates the complete transition.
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
//     data-inputs and no outputs; action-specific scripts document those.
//   Context var 0: Byte actionCode*10 + actionOutputIndex. Each spent input
//     has its own extension; this core uses only the action code.
{
  val v = getVar[Byte](0).get
  val action = v / 10
  val openDispute = 1
  val dealIndex = if (action <= openDispute) 0 else 1
  val actionBox = INPUTS(2)

  val actionNfts = Coll(
    %%SOURCE_REPORT_ACTION_NFT%%, %%OPEN_DISPUTE_ACTION_NFT%%, %%NO_DEAL_MERGE_ACTION_NFT%%,
    %%SERVICE_MERGE_ACTION_NFT%%, %%USER_PAYOUT_ACTION_NFT%%
  )

  // Bind this deal to its expected position and select exactly one action NFT.
  val actionValid = actionBox.tokens(0)._1 == actionNfts(action.toInt)

  // The action contract authenticates this deal and all transition outputs.
  sigmaProp(INPUTS(dealIndex).id == SELF.id && actionValid)
}

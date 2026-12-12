// This box: Rosen pool tracker core. It authenticates the action-NFT input;
// action-specific contracts validate the complete transition.
//
// TOKENS
//   tokens(0): pool NFT identifying the pool and its source/destination role.
//   tokens(1): dispute tokens, spent to create disputes and returned on R3.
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
//     data-inputs, registers, tokens, or outputs directly; action scripts
//     document and validate those fields.
//   Context var 0: Byte actionCode*10 + actionOutputIndex. The core uses only
//     the action code; the low digit is interpreted by the action contract.
//     0=AdmitOperator, 1=CreateDispute (OpenDispute NFT), 2=ConsumeReport
//     (SourceReport/NoDealMerge/ServiceMerge/UserPayout NFT), 3=OperatorExit,
//     4=TopUp. Each spent input has its own context extension.
{
  val v = getVar[Byte](0).get
  val action = v / 10
  val admitOperator = 0
  val createDispute = 1
  val consumeReport = 2
  val trackerIndex = if (action == createDispute || action == consumeReport) 3 else 0
  val actionBox = INPUTS(2)
  val actionNfts = Coll(
    Coll(%%ADMIT_OPERATOR_ACTION_NFT%%),
    Coll(%%OPEN_DISPUTE_ACTION_NFT%%),
    Coll(%%SOURCE_REPORT_ACTION_NFT%%, %%NO_DEAL_MERGE_ACTION_NFT%%, %%SERVICE_MERGE_ACTION_NFT%%, %%USER_PAYOUT_ACTION_NFT%%),
    Coll(%%OPERATOR_EXIT_ACTION_NFT%%),
    Coll(%%TOP_UP_ACTION_NFT%%)
  )

  val actionNft = actionBox.tokens(0)._1
  val actionValid = actionNfts(action.toInt).exists({ (nft: Coll[Byte]) => nft == actionNft })

  // Bind the tracker to its action-specific position and require one action NFT.
  sigmaProp(INPUTS(trackerIndex).id == SELF.id && actionValid)
}

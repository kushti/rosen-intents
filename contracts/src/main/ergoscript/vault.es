// VAULT TEMPLATE (per seed/vault.md), modeled on the Basis reserve contract
// (basis.es). This file is a TEMPLATE, not a deployable contract: the vault
// lifecycle is fixed here, and the application-specific unlock logic is
// substituted at compile time into the BUSINESS_LOGIC slot (see below).
//
// WHAT THE CORE GUARANTEES (all deployments, regardless of business logic):
//   * the vault box can always be topped up, by anyone, without a signature;
//   * the owner can only exit in two phases: announce (R7 set to the
//     announcement height), then, after WITHDRAWAL_PERIOD blocks, withdraw
//     everything; both phases need the owner's signature;
//   * an announced withdrawal can never be cancelled or altered by any other
//     path — including the application's unlock — and the unlock path stays
//     live during the waiting period (counterparties get WITHDRAWAL_PERIOD
//     blocks to take their share before the owner can exit);
//   * at most one vault input of this owner per transaction, so unsigned
//     paths (top-up) cannot be used to satisfy two inputs with one output.
//
// WHAT THE BUSINESS LOGIC MUST DO ITSELF (the core does NOT check):
//   * fund conservation on the unlock path, if partial unlocks are allowed
//     (the core only pins the recreated box's script, tokens and registers;
//     the amount leaving the vault is the application's decision);
//   * its own authorization (signatures, oracle data inputs, AVL proofs, ...);
//   * its own replay protection;
//   * discipline for the application registers R5, R6, R8, R9 — and, if it
//     uses any of them, an APP_REGS_PRESERVED expression (default: true,
//     i.e. NOT preserved) so top-up/announce cannot wipe them.
//
// Registers:
//   R4 GroupElement   owner key — owned by the core
//   R7 Long           withdrawal announcement height; absent or 0 = none
//                     pending — owned by the core
//   R5, R6, R8, R9    free for the application; the core never reads them
//
// (Dense packing: on-chain registers must be set without gaps, so once an
// announcement writes R7 the box must also carry R5 and R6 — applications not
// using them fill them with placeholders, e.g. empty Coll[Byte].)
//
// Compile-time constants (substituted by ContractCompiler):
//   WITHDRAWAL_PERIOD    Long  blocks between announcement and withdrawal
//   MIN_TOPUP            Long  minimum top-up increment (nanoERG)
//   BUSINESS_LOGIC       raw ErgoScript block evaluating to SigmaProp, used as
//                        the unlock branch (action #0). In scope: ownerKey,
//                        selfOut, announcedHeight, actionIndex, uniqueVaultInput,
//                        selfPreserved, announcementPreserved.
//   APP_REGS_PRESERVED   raw ErgoScript Boolean expression over SELF/selfOut
//                        preserving the application registers on top-up and
//                        announce. Default "true" — an application using
//                        R5/R6/R8/R9 MUST substitute its own expression.
//
// Actions (context variable #0, a Byte packed as action * 10 + outputIndex,
// as in basis.es; the index selects the recreated vault box in OUTPUTS, so
// multiple unlocks can share one transaction; single-path spends use 0):
//   #0  unlock        — BUSINESS_LOGIC, wrapped by the core: selfPreserved &&
//                       announcementPreserved
//   #1  top up        — no signature; value grows by >= MIN_TOPUP, registers
//                       preserved
//   #2  announce      — owner signature; sets R7 >= HEIGHT (no backdating,
//                       one-shot), no funds leave
//   #3  complete      — owner signature; after WITHDRAWAL_PERIOD, takes all
//                       funds, destroying the vault box
// Any other action code is rejected.
{
  val v = getVar[Byte](0).get
  val action = v / 10
  val actionIndex = v % 10 // recreated vault box position in OUTPUTS

  val ownerKey = SELF.R4[GroupElement].get // vault owner's key
  val selfOut = OUTPUTS(actionIndex)

  // Withdrawal announcement height (0 if no withdrawal is pending)
  val announcedHeight = SELF.R7[Long].getOrElse(0L)

  // SECURITY: at most one vault input of this owner may be spent in a
  // transaction (same argument as basis.es). Top-up needs no signature, so
  // without this check two vault inputs with the same owner whose registers
  // match after the action could both be satisfied by ONE output, letting a
  // third party extract the difference between the two vaults.
  val uniqueVaultInput = INPUTS.filter({ (in: Box) =>
    in.propositionBytes == SELF.propositionBytes &&
    in.R4[GroupElement].isDefined && in.R4[GroupElement].get == ownerKey
  }).size == 1

  // Common checks for the paths recreating the vault box (ERG value and R7
  // are checked per path; application registers via appRegsPreserved).
  val selfPreserved =
    uniqueVaultInput &&
    selfOut.propositionBytes == SELF.propositionBytes &&
    selfOut.tokens == SELF.tokens &&
    selfOut.R4[GroupElement].get == ownerKey

  // A pending withdrawal announcement (if any) must be carried over unchanged:
  // no path other than complete-withdrawal may cancel or move it.
  val announcementPreserved = selfOut.R7[Long].getOrElse(0L) == announcedHeight

  // Application register preservation on core paths (substituted; see header).
  val appRegsPreserved = %%APP_REGS_PRESERVED%%

  if (action == 0) {
    // unlock — application business logic; the core only pins the recreated
    // box and protects a pending announcement. Everything else (amounts,
    // conditions, proofs, register updates) is the application's.
    val businessLogic: SigmaProp = %%BUSINESS_LOGIC%%
    businessLogic && sigmaProp(selfPreserved && announcementPreserved)
  } else if (action == 1) {
    // top up — anyone may add funds; nothing else may change.
    sigmaProp(
      selfPreserved &&
      appRegsPreserved &&
      announcementPreserved &&
      (selfOut.value - SELF.value >= %%MIN_TOPUP%%)
    )
  } else if (action == 2) {
    // announce withdrawal — one-shot, no backdating (>= to tolerate delayed
    // block inclusion), no funds leave at announcement time.
    sigmaProp(
      selfPreserved &&
      appRegsPreserved &&
      selfOut.value >= SELF.value &&
      selfOut.R7[Long].get >= HEIGHT &&
      announcedHeight == 0L
    ) && proveDlog(ownerKey)
  } else if (action == 3) {
    // complete withdrawal — after the waiting period the owner can take all
    // funds, destroying the vault box. The owner's signature covers the whole
    // transaction, so the destination of funds and tokens is free.
    sigmaProp(
      announcedHeight > 0L &&
      HEIGHT >= announcedHeight + %%WITHDRAWAL_PERIOD%%
    ) && proveDlog(ownerKey)
  } else {
    sigmaProp(false)
  }
}

# Rosen Intents - On-chain Secured Crosschain Swaps Neutral Protocol

Different blockchains provide very different properties and experience. 
Old bitcoins are moving to Monero before reaching a centralized exchange;  
Ethereum provides basic DeFi with deepest liquidity etc. New blockchains and 
blockchains coming (such as DarkFi) are ignored by large CEXes if they are not 
scammy enough (it is enough to be a Proof-of-Work blockchain just and then 
no chance to get listed on Binance these days), so would be good to provide 
multichain liquidity access for them since day one.

We believe that cross-chain experience should be super simple for the end user, 
and also be safe (so no custody by any party), no-KYC (as KYC is danger to users), 
permissionless, capital efficient and efficient in general. A platform providing such experience should be unstoppable and 
trust-minimized at all levels. Only then, enormous flows of liquidity will 
adopt it with time. 

In this proposal, we introduce Rosen Intents, a system of permissionless market 
makers providing swap services secured by vaults on Ergo blockchain. In the optimistic 
case, user just sends, for example, USDT on Ethereum, and swap service sends back XMR. That 
is super simple. However, sometimes swap service does not send XMR back (maybe claiming that 
USDT is not received). In this case dispute on Ergo chain happens. Trust in dispute process is reduced by on-chain 
contract to trust in federated oracle pool reporting events. Federated oracle pool is 
pre-agreed on by both parties, different pools compete for quality of reporting. No permission is needed to start a pool.
Open-source user interface (as well as agentic interface) allows for the process to be fully self-sovereign.

That system is inspired by escrow services and guarantee funds used by some swap services (eg many swap services for 
Monero are using OrangeFren guarantee).

AML or any other checks are subject to market makers' decisions. A market maker is getting sender and receiver address and
free to accept or reject a deal. Once a deal is accepted and signed, it must be executed by the market maker (swap service). 

In the rest of the writing we provide details on swap process, vault contract design, oracle pool design, proposed 
development process and roadmap.

## Motivating Example

Assume one wants to exchange ETH for BTC. He is visiting aggregator website (or running a local desktop application, 
or mobile application), connecting wallet (or submitting sending wallet address), providing ETH amount and BTC address, 
approving swap plan (maybe choosing one of few), and getting BTC. What is different in Rosen Intents experience, 
is that no KYC can be asked in principle, and no deal can be stopped. If ETH is sent but BTC is not received, the user 
is just getting the vault's secured asset (rsETH or rsBTC here) on Ergo blockchain, which can later be sent 
to the corresponding blockchain via a Rosen Bridge or used in Ergo DeFi. So the chance to lose money is negligible  
(modulo network, conversion and dispute fees).

Under the hood, the deal is secured by collateralized vault, which is provided by a swap service, two payment-reporting oracle pools, 
and an attestation pool whose role may coincide with either payment pool. For our example, one payment pool is watching ETH side, while another is watching BTC. 

## Guiding Principles

* Trust minimization on all the levels. And as trustless relays are still doable only for Bitcoin (and implemented 
only as prototypes, on Ergo and Ethereum), we need to use oracles. So the main idea is to reduce all the trust assumption to the oracle 
problem, and minimize trust in oracle via permissionless and most secure at the moment design (federation, which can be 
created permissionlessly, but with fixed validators set, no threshold sigs etc)
* Simplicity
* Capital efficiency
* Permissionless
* Precise control in truly p2p way

## Swap Process

* To become a swap service, it is needed to make a vault on Ergo blockchain. A vault is securing deals, possibly multiple 
deals at the same time. One swap service (public key) may have multiple vaults in different currencies. A vault can secure a swap if 
its currency is a sending or receiving currency of a payment (in case of receiving currency, receiving amount, so sending
 minus fees is secured. So user would likely try to avoid such vaults, if alternatives are available, but there could be no better choice sometimes). 
USE stablecoin, which is 1:1 USD-pegged, can be used to secure USDT, USDC or DAI deals, rsBTC (Rosen bridge wrapped BTC) 
can be used for BTC, rsETH for ETH, rsXMR for XMR etc. Swap service may secure multiple deals at the same time, 
including with self or associated parties, so there is need to secure it from over-signing, which is described in the 
vault contract section.

* A user is submitting sending and receiving addresses (on eg. Ethereum and Monero, in case of USDT-XMR swap), as well as backup 
address on Ergo, currency (eg USDT) and amount to UI (user interface). 
UI is spreading the data among swap services. Service must decide at this point whether it is willing to work with the 
addresses provided by user or not. If service is willing to serve a user, it provides a minimum amount user would receive, 
and if user agrees, it provides a signature on a message which contains (vault id, nonce, source blockchain, sending address, 
service deposit address, backup address, source currency, amount for user to send, destination blockchain, receiving address, minimum amount 
for user to receive, timestamp, oracle pool id for sending event, oracle pool id for receiving event). UI can break a 
big order into smaller chunks, and a message is signed for every chunk. Each payment proof must be bound to a single deal, 
with unique service deposit addresses or payment tags recommended for easier monitoring. Before the user sends funds, at least 5 of 8 operators
of the vault's attestation oracle pool must also sign the message, thus showing they are ready for the deal and have not signed a different message for the same vault and nonce. 

* If user has not received payment, he has a time window to start a dispute (e.g. from 4 to 12 hours since the message is signed). 
Anyone may open a dispute by presenting the signed message, payout always goes to the backup address from the message, 
so the opener can not redirect funds. 
If the oracle pools show during the dispute that the user made payment and the service did not, the user receives the sending or receiving amount (whatever currency the vault supports) 
from the vault, paying 0.2% to each payment pool, 0.05% to the attestation pool and 0.1% UI fee (0.55% in total) from the payout; otherwise, the dispute is closed in the favor of swap service. 

* In case of successful payment, the service is paying 0.05% to each of the sending, receiving and attestation pools and 0.05% UI dev fee for default UI, so
0.20% for all the four parties charged on every transaction. 



## Vault Contract

The vault contract has standard paths for topping it up, withdrawing funds (after one-week delay). To parallelize deals processing,
the contract UTXO has deal tokens (with many, potentially, billions, minted before vault deployment and all locked in the box), and for a signed and pool-stamped 
message hash presented (via context extension var of an input), message hash is added into insert-only deal tree (see details on the tree key -> value 
format below), and a deal process is started in a child UTXO with a deal token and data in registers. Once the deal is reaching a final state, with payment to a user or not, deal UTXO is merged with 
the vault with deal token necessarily sent back, and quota released in the vault box.

A vault also tracking its obligations with the same deals tree. Obligations are tracked via messages signed by 
a swap service committed via a tree containing nonce -> hash message, with last nonce and 
cumulative outstanding amount stored in registers of the vault box. The vault box also stores an attestation pool NFT id, 
and this pool attests to nonce uniqueness for every deal involving the vault. 
Again, the message format is (vault_id, nonce, source blockchain, sending address, service deposit address, backup address, 
source currency, amount for user to send, destination blockchain, receiving address, minimum amount for user to receive, 
timestamp, oracle pool id for sending event, oracle pool id for receiving event), where vault_id is id of unique vault NFT. 
Nonce here must be always increasing (sequentially), this is enforced by the vault contract, which is also checking that 
cumulative outstanding amount never exceeds the vault value. On a deal, a swap service is signing both message and (nonce, amount, message hash), 
the latter serving as equivocation evidence, and a commitment transaction spending the vault box records 
the message hash in the tree. If the vault is caught in signing two different full deal messages in the format above with the same nonce, 
including the case where a signed message was never committed while the tree moved past its nonce with a different 
commitment, a valid 5-of-8 attestation pool stamp on one message together with the service signatures on both messages
transfers the vault into a non-operating state (no new obligations or deals, the stamped deal and pending disputes still resolved normally).

### Deal Contract States

Deadline is 6 hours

User submitting request, service and attestation pool signed, commitment made - quota reserved
User not paid before deadline - vault claiming no deal - quota released, no fees paid
User paid before deadline, Service not paid before deadline * 2 - dispute, user pays 0.2% to each payment pool + 0.05% to the attestation pool + 0.1% UI fee (0.55% in total)
User paid before deadline, Service paid before deadline * 2 - quota released, no dispute, service pays 0.05% to each of the three pools + 0.05% UI fee (0.20% in total)
User paid before deadline, Service paid before deadline * 2 - vault claiming deal - service pays 0.05% to each of the three pools + 0.05% UI fee (0.20% in total)


### Deal Contract

Approximate height of deal start is written into a deal box register, and the deal contract specifies the maximum ERG fee it can pay for dispute creation. After 2 hours the vault owner (key) may start  
a claim that user is not paid. If no oracle pool report on user's payment happened in 4 more hours, dispute 
is finished and the box can be merged back with the vault box. If user's payment in sending currency is reported by 
a required oracle pool, the deal moves into the user-paid/service-not-paid state and deadline is prolonged for another 6 hours; 
with no more action the box is going to a user. If swap service's payment in receiving currency is submitted by an oracle pool 
(could be different from the first one), the dispute is finishing immediately in favor of swap service and the collateral is going to back into the vault.

After vault withdrawal announced, topping up is not possible, and new obligations can be committed for one day after the announcement height. During this period, 
anyone holding a valid pool-stamped deal message can register the deal from the current vault state without further service authorization, 
using the normal nonce, tree, deal-token and quota rules. Withdrawal by vault can be completed after the one-week delay
under the owner key. Deals and disputes are normally finished in much less time than one week; withdrawing with open deals
abandons them and leaves their boxes and reserved collateral permanently unspendable.

## Rosen Oracle Pools

Anyone can start a pool, but then to join it, RSN + ERG collateral is required (in future, slashing can be implemented), and also 
 approval from all the current oracle pool participants is needed. Each pool is about 8 operators, with a threshold of 5 datapoints.

Initial price is 50000 RSN + 500 ERG per oracle position.
An oracle pool is attesting deal messages for vaults using it as their attestation pool before payment, and tracking payment events when a dispute happens.  

Known oracle pool designs are delivering numerical datapoints epoch-by-epoch. For Rosen Intents, we need for oracle 
pool which can deliver datapoints irregularly, maybe multiple at the same time.

For that, we have different oracle pool design here. A pool tracker box initially contains 100,000,000 dispute tokens.
A dispute can be started (ie dispute box may be created) while a deal box exists, by anyone. The transaction creating the dispute box takes the pool tracker and deal boxes as inputs, recreates the deal box in dispute state with its token, terms and original deal identifier preserved, and pays the dispute-box ERGs from the deal box up to the maximum fixed by its contract. A pool box is remembering disputes via (vault id, nonce) -> dealbox_id 
insert-only tree. For every dispute, one token is withdrawn into a box with dispute contract. This contract works like one-epoch voting, 
with deal box ID written into a register to the dispute box. Similarly to ordinary oracle pools, there is oracle voting and collection phase. One
 month after, the dispute box can be merged back with the tracker box, with the token and the ERGs sent to the tracker box. A dispute 
box has also additional path allowing to collect ERGs from it by burning a dispute token after 3 years, to incentivize 
storage rent (happening every 4 years on Ergo, so the dispute token should be burnt ahead of that to prevent dispute box 
collection by miners).

A pool tracker also initially contains 8 oracle operators token. To get a token, one needs to start a voting,
get approval from all other operators, and then lock 50000 RSN + 500 ERG to get oracle operator token. Once 8 positions
are taken, the pool is formed, and no further changes of operators are possible.

Threshold signatures are not used in oracle pool design. In 2026, threshold signatures in the presence of malicious 
operators are often insecure (see TSSHOCK attacks against Thorchain, or infrastructure exploits against Chainflip 
operators). There is no inter-operator offchain communication in the oracle pool protocol.

Admission is irreversible, including while the pool is forming.

## Offchain

### Interactions

Here we specify which interactions are needed for vault deployment and swap process
* for a swap, user needs to send request to aggregator service which is then polling swap services. A service is 
answering with possible executions (eg for 100%, 50%, 20%, 10% of the order size, for big orders). Aggregator is 
choosing best execution plan and sending a confirmation to a user. Once user confirms, services are asking for signatures. 
Attestation pool operators then independently sign the deal message if they have not signed a different message for the same vault and nonce. 
Once the user has collected at least 5 of 8 attestation pool signatures and unconfirmed commitment transactions spending vault boxes reach the mempools,
swap can be started (user may send funds). User is asked to store a certificate for the swap, which contains one-time 
Ergo blockchain private key for a dispute along with other data needed for it

### Here we specify how interactions from above are implemented.

## UI

UI consists of swap services admin app (default implementation is web application which can be hosted), and user app (
default implementation is also web application, but desktop and mobile applications are possible too)

## Trust Assumptions

Security of swaps is reduced to oracle reporting after all, the rest is reduced to on-chain contracts. 
Oracle pool liveness is critical for dispute resolution.

## Permissionlessness

Why we consider Rosen Intents as permissionless trading tool? It is run on top of proof-of-work blockchain, with growing 
number of p2p pooled hashrate via Lithos protocol. All the frontends and other parts will be fully open-sourced under 
public domain license. Anyone can start an oracle pool. Anyone can run a vault service. 

The questions of compliance with requirements of different jurisdictions, religions, political affiliation and so on is 
left to swap services. They know incoming wallet address in advance (where it is available, private chains may not have 
it) and free to reject based on that. They can not require KYC though. They do not know metadata (in case of self-hosted 
UI used and network privacy no one has them).

## Malicious Swap Services

Not only a user can be malicious. A swap service may send tainted USDT or BTC. There are two solutions for that:
* UI can collect user's feedback. New swap service would get testing amounts before being evaluated based on feedback.
  This approach is gameable though.
* An oracle pool may avoid reporting transfers from addresses above certain AML score as "payments". User then has
  control over minimal quality of incoming money in the eyes of AML services by choosing pools it can trust.

## Development

In the age of LLMs and during the hack season, development culture is changing rapidly. I think it should be organized as 
open-source movement, where most of standard code done by LLMs, but discussed by humans, crosschecked, and critical parts are
human-verified. Contributions are accounted via credit on Basis, and then covered by fees and may be Rosen tokens (as Rosen 
volumes would go up to serve the vaults, likely).

## Getting Started

I think it is worth to start with concrete exchange directions and invite swap services ASAP to get feedback. 
Monero on-ramp (from DAI and BTC, for example) is the good candidate for first direction. 
Both BTC and DAI are sufficiently censorship resistant options.

## Additional Notes

### Roadmap

We can start with trusted centralized oracles for Monero, ARRR (Pirate Chain), Firo, and Zano, while implementing vaults, 
deal and dispute contracts, the UI, and the off-chain flow. Federated oracle pools will follow, with migration 
performed by deploying new vault contracts rather than modifying existing vaults. 

### Quota DDoS

An attacker may try to attack services by sending requests and then refusing to pay. This would require for quite short 
payment deadline for user. Services may introduce defensive policies, eg banning non-paying addresses or even addresses 
linked with non-paying addresses, introducing strict quotas for first-time addresses etc. The user-did-not-pay outcome must remain free, 
as charging it would let attackers drain vaults through abandoned requests.

### TODOS:

* should the attestation pool be merged with the sending or receiving pool?
* how to generate the Ergo backup address easily in the UI? We assume that user does not know about Ergo in general case
* offchain deal negotiation, with onchain commitment and dispute resolution, to avoid blockchain bloat
* explore a Nostr-based public bulletin board with application-specific events for service and pool advertisements, encrypted negotiations, public deal hashes, attestations, and equivocation evidence, using NIP-44/NIP-59 for encrypted contents and multiple independent relays for availability, following precedents such as NIP-90 data vending machines, NIP-34 git collaboration, and NIP-99 classified listings; relays should help detect conflicting nonces but not replace attestation-pool and Ergo commitment nonce safety
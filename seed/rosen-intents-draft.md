# Rosen Intents — original draft (verbatim)



UTXO is already intent friendly. Even more, ErgoScript whitepaper is defined the act of exchange between Alice and Bob via ErgoTree level intents basically.

Now the question is how to make it cross-chain, market maker and nice UX friendly.

First , cross-chain. For cross-chain events, we can use contracts from oracle pools but make oracle operators group chosen from pools of RSN holders.

A user is doing orders via UX , after round of offchain exchange with market-makers on-chain orders created, if order is big a lot of order contracts could created on-chain for streaming swaps. We call user's orders the "maker" orders (even if users are not market-makers).

There is separate UX for market-makers, in form of API + MCP + dashboard.

In case of cross-chain swap, before creating order , user and market-maker agree on oracles being used, from the active pool.

Lets consider case where one asset is on Ergo blockchain, another is not, for example, BNB for rsBTC:

* MM has a contract on Ergo . MM can refund only after publicly starting it and 12 hours cooling off period
* MM signs a note with deal details and one-shot oracle pool NFT id to be trusted.
* anyone can present a signed note by MM and send rsBTC for it to recipient, when oracle pool also reports even (BNB transfer on BSC) . MM contract remembers the note so it is not possible to present it after

Let's consider hardest case where both assets in deal live outside Ergo blockchain, for example, BNB on BSC for rsBTC: " lets consider how to expland it in a spec (maybe hardest case is not required atm)

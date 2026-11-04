Vault design pattern
--------------------

A vault is a box with contract which holds ERG (or custom tokens) which is created by some party, can be withdrawn 
after some time since announcement, can be topped up at any moment, and also contains some contractual logic for funds locked, 
for example, if trusted oracle is reporting event X, Y ERG (or tokens) can be withdrawn, or withdrawal can be done by presenting 
a (previously not seen) signed message of vault owner.

Examples:
* Basis
* ChainCash
* Insuramp (cash-to-crypto on- and off-ramp)
* cash-2-cash (cash-2-cash solution)
* Rosen Intents


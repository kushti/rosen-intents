package p2pgate.monero

fun main(args: Array<String>) {
    val out = try {
        Cli.run(args)
    } catch (e: IllegalArgumentException) {
        System.err.println("error: ${e.message}")
        kotlin.system.exitProcess(1)
    }
    println(out)
}

/**
 * Minimal manual-arg CLI (`specs/monero-implementation.md` §1). Output is JSON
 * with lowercase hex; no addresses are logged beyond the requested output.
 */
object Cli {

    fun run(args: Array<String>): String {
        require(args.isNotEmpty()) { usage() }
        val options = parseOptions(args.drop(1))
        return when (args[0]) {
            "decode" -> {
                val info = MoneroAddress.decodeAddress(options.required("address"))
                "{\"network\":\"${info.network.name.lowercase()}\",\"kind\":\"${info.kind.name.lowercase()}\",\"bytes\":\"${info.bytes.toHex()}\"}"
            }
            "address-hash" -> {
                val info = MoneroAddress.decodeAddress(options.required("address"))
                val invoiceId = hexToBytes(options.required("invoice"))
                "{\"addressHash\":\"${Hashes.addressHash(info, invoiceId).toHex()}\"}"
            }
            "proof-message" -> {
                val dealId = hexToBytes(options.required("deal-id"))
                ProofMessage.proofMessage(dealId)
            }
            "event" -> {
                val info = MoneroAddress.decodeAddress(options.required("address"))
                val invoiceId = hexToBytes(options.required("invoice"))
                val txid = hexToBytes(options.required("txid"))
                val amount = options.required("amount").toULong()
                val height = options.required("height").toULong()
                val bytes = Event.eventBytes(info, 1, 1, invoiceId, txid, amount, height)
                "{\"network\":\"${info.network.name.lowercase()}\",\"addressHash\":\"${Hashes.addressHash(info, invoiceId).toHex()}\",\"bytes\":\"${bytes.toHex()}\",\"id\":\"${Event.eventId(bytes).toHex()}\"}"
            }
            else -> throw IllegalArgumentException("unknown command '${args[0]}'\n${usage()}")
        }
    }

    private fun parseOptions(args: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = 0
        while (i < args.size) {
            val key = args[i]
            require(key.startsWith("--") && i + 1 < args.size) {
                "bad arguments: ${args.joinToString(" ")}"
            }
            out[key.removePrefix("--")] = args[i + 1]
            i += 2
        }
        return out
    }

    private fun Map<String, String>.required(name: String): String =
        this[name] ?: throw IllegalArgumentException("missing --$name")

    private fun usage(): String = """
        usage:
          decode --address <addr>
          address-hash --address <addr> --invoice <hex>
          event --address <addr> --invoice <hex> --txid <hex> --amount <piconero> --height <n>
          proof-message --deal-id <64 hex>
    """.trimIndent()
}

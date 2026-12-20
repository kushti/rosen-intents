package p2pgate.monero.verifier

import org.slf4j.LoggerFactory

/**
 * The verifier's log sink (`specs/monero-implementation.md` §6). Log lines carry
 * `dealId`, status and counts — never the full address, a proof, or a txid.
 * The interface exists so the redaction test (§7.2.6) can capture a full
 * happy-path run without scraping a logging framework's output.
 */
interface EventLog {
    fun info(message: String)
    fun warn(message: String)
}

class Slf4jEventLog(name: String) : EventLog {
    private val logger = LoggerFactory.getLogger(name)
    override fun info(message: String) = logger.info(message)
    override fun warn(message: String) = logger.warn(message)
}

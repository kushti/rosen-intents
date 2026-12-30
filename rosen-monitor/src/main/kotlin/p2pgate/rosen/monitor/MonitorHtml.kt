package p2pgate.rosen.monitor

import java.net.URLEncoder

object MonitorHtml {
    fun index(application: MonitorApplication, state: MonitorDealState? = null, sourceAsset: String? = null, deploymentId: String? = null): String {
        val overviews = if (deploymentId == null) application.overviews() else listOf(application.store(deploymentId).overview())
        val overviewRows = overviews.joinToString("") {
            "<tr><td>${it.deploymentId.link("/?deployment=${it.deploymentId.url()}")}</td><td>${it.chainHeight}/${it.nodeHeight}</td><td>${it.activeDeals}</td><td>${it.terminalDeals}</td><td>${it.openDisputes}</td><td>${it.activeIssues}</td></tr>"
        }
        val deals = application.deals(deploymentId, MonitorDealFilter(state = state, sourceAsset = sourceAsset, limit = 100)).items
        val dealRows = deals.joinToString("") { deal ->
            "<tr><td>${deal.dealId.link("/deals/${deal.deploymentId.url()}/${deal.dealId.url()}")}</td><td>${deal.state}</td><td>${deal.serviceId}</td><td>${deal.sourceChain}:${deal.sourceAsset}</td><td>${deal.destinationChain}:${deal.destinationAsset}</td><td>${deal.sourceAmount}</td><td>${deal.commitHeight}</td></tr>"
        }
        val serviceRows = overviews.flatMap { application.services(it.deploymentId) }.joinToString("") {
            "<tr><td>${it.displayName.html()}</td><td>${it.vaults}</td><td>${it.activeDeals}</td><td>${it.settledDeals}</td><td>${it.refundedDeals}</td><td>${it.paidOutDeals}</td><td>${it.collateralAmount}</td><td>${it.reservedCollateral}</td></tr>"
        }
        val assetRows = overviews.flatMap { application.store(it.deploymentId).assetStats() }.joinToString("") {
            "<tr><td>${it.sourceChain}:${it.sourceAsset}</td><td>${it.destinationChain}:${it.destinationAsset}</td><td>${it.outcome}</td><td>${it.deals}</td><td>${it.committedSourceAmount}</td><td>${it.minimumDestinationAmount}</td><td>${it.collateralPayoutAmount}</td></tr>"
        }
        val issueRows = overviews.flatMap { application.store(it.deploymentId).allIssues() }.filter { it.active }.sortedWith(compareByDescending<MonitorIssue> { it.severity.ordinal }.thenBy { it.lastHeight }).joinToString("") {
            val target = it.dealId?.let { dealId -> "/deals/${it.deploymentId.url()}/${dealId.url()}" } ?: "/issues"
            "<tr><td>${it.severity}</td><td>${it.rule.link(target)}</td><td>${it.objectId.html()}</td><td>${it.evidence.html()}</td><td>${(it.recommendedAction ?: "").html()}</td></tr>"
        }
        val stateOptions = buildString {
            append("<option value=''>all</option>")
            MonitorDealState.entries.forEach { append("<option${if (state == it) " selected" else ""}>${it.name}</option>") }
        }
        val deploymentInput = deploymentId?.let { "<input type='hidden' name='deployment' value='${it.html()}'>" } ?: ""
        return page(
            "Rosen protocol monitor",
            "<h1>Rosen protocol monitor</h1><nav><a href='/'>Overview</a> · <a href='/issues'>Issues</a> · <a href='/traces'>Traces</a></nav>" +
                "<h2>Deployments</h2><table><tr><th>Deployment</th><th>Height</th><th>Active</th><th>Terminal</th><th>Disputes</th><th>Issues</th></tr>$overviewRows</table>" +
                "<h2>Issues</h2><table><tr><th>Severity</th><th>Rule</th><th>Object</th><th>Evidence</th><th>Next action</th></tr>$issueRows</table>" +
                "<h2>Swap services</h2><table><tr><th>Service</th><th>Vaults</th><th>Active</th><th>Settled</th><th>Refunded</th><th>Paid out</th><th>Collateral</th><th>Reserved</th></tr>$serviceRows</table>" +
                "<h2>Assets</h2><table><tr><th>Source</th><th>Destination</th><th>Outcome</th><th>Deals</th><th>Committed source</th><th>Minimum destination</th><th>Collateral payout</th></tr>$assetRows</table>" +
                "<h2>Deals</h2><form>$deploymentInput<select name='state'>$stateOptions</select><input name='sourceAsset' placeholder='source asset' value='${(sourceAsset ?: "").html()}'><button>Filter</button></form>" +
                "<table><tr><th>Deal</th><th>State</th><th>Service</th><th>Source</th><th>Destination</th><th>Amount</th><th>Commit</th></tr>$dealRows</table>",
        )
    }

    fun traces(application: MonitorApplication): String {
        val rows = application.overviews().flatMap { overview ->
            application.store(overview.deploymentId).traces().map { overview.deploymentId to it }
        }.sortedWith(compareByDescending<Pair<String, CachedTrace>> { it.second.summary.lastActivityAt }.thenBy { it.second.summary.traceId })
            .joinToString("") { (deploymentId, cached) ->
                val summary = cached.summary
                val dealLink = summary.dealId?.let { dealId -> dealId.link("/deals/${deploymentId.url()}/${dealId.url()}") } ?: ""
                "<tr><td>${summary.traceId.link("/traces/${deploymentId.url()}/${summary.traceId.url()}")}</td><td>$dealLink</td><td>${cached.source.html()}</td><td>${summary.messageCount}</td><td>${summary.observationCount}</td><td>${summary.errorCount}</td><td>${summary.retryCount}</td><td>${summary.complete}</td><td>${cached.refreshedAt}</td></tr>"
            }
        return page(
            "Rosen traces",
            "<h1>Rosen traces</h1><nav><a href='/'>Overview</a> · <a href='/issues'>Issues</a> · <a href='/traces'>Traces</a> · <a href='/traces'>Traces</a></nav>" +
                "<table><tr><th>Trace</th><th>Deal</th><th>Source</th><th>Messages</th><th>Observations</th><th>Errors</th><th>Retries</th><th>Complete</th><th>Refreshed</th></tr>$rows</table>",
        )
    }

    fun deal(details: MonitorDealDetails, flows: List<CachedTrace>): String {
        val deal = details.deal
        val chainRows = details.events.map { event ->
            "<tr><td>height ${event.height}</td><td>ERGO</td><td>${event.type}</td><td>${event.transactionId}</td><td></td></tr>"
        }
        val traceRows = flows.flatMap { cached ->
            cached.flow.messages.flatMap { message ->
                message.observations.map { observation ->
                    "<tr><td>time ${observation.recordedAt}</td><td>${observation.transport}</td><td>${message.message.messageType.html()} / ${observation.phase}</td><td>${observation.actor.html()}</td><td>${observation.status.html()} ${(observation.error ?: "").html()}</td></tr>"
                }
            }
        }
        val disputes = details.disputes.joinToString("") {
            "<tr><td>${it.disputeId}</td><td>${it.kind}</td><td>${it.votes.size}</td><td>${it.result}</td><td>${it.votingDeadline}</td><td>${it.consumedHeight ?: "active"}</td></tr>"
        }
        val traces = details.traces.joinToString("") {
            "<li>${it.traceId.link("/traces/${deal.deploymentId.url()}/${it.traceId.url()}")} — ${it.messageCount} messages, ${it.errorCount} errors, ${it.retryCount} retries, complete=${it.complete}</li>"
        }
        val issues = details.issues.joinToString("") { "<li>${it.severity} ${it.rule}: ${it.evidence.html()} ${(it.recommendedAction ?: "").html()}</li>" }
        return page(
            "Deal ${deal.dealId}",
            "<h1>Deal ${deal.dealId}</h1><p><a href='/'>Overview</a></p><dl>" +
                "<dt>State</dt><dd>${deal.state}</dd><dt>Service</dt><dd>${deal.serviceId}</dd><dt>Vault</dt><dd>${deal.vaultId}</dd>" +
                "<dt>Pair</dt><dd>${deal.sourceChain}:${deal.sourceAsset} → ${deal.destinationChain}:${deal.destinationAsset}</dd>" +
                "<dt>Committed source</dt><dd>${deal.sourceAmount}</dd><dt>Minimum destination</dt><dd>${deal.minimumReceiveAmount}</dd>" +
                "<dt>Collateral payout</dt><dd>${deal.payoutAmount} ${deal.collateralAssetId}</dd><dt>Commit</dt><dd>${deal.commitHeight} ${deal.commitTransactionId}</dd>" +
                "<dt>Source timeout</dt><dd>${deal.sourceTimeoutHeight}</dd><dt>Service deadline</dt><dd>${deal.serviceDeadline ?: "pending"}</dd></dl>" +
                "<h2>Issues</h2><ul>$issues</ul><h2>Disputes</h2><table><tr><th>Dispute</th><th>Kind</th><th>Votes</th><th>Result</th><th>Deadline</th><th>Consumed</th></tr>$disputes</table>" +
                "<h2>Traces</h2><ul>$traces</ul><h2>Combined chain and off-chain timeline</h2>" +
                "<table><tr><th>Position</th><th>Transport</th><th>Event</th><th>Actor/transaction</th><th>Status</th></tr>${(chainRows + traceRows).joinToString("")}</table>",
        )
    }

    fun trace(deploymentId: String, cached: CachedTrace): String {
        val messages = cached.flow.messages.sortedWith(compareBy({ it.message.sentAt }, { it.message.messageId }))
        val sequence = messages.joinToString("\n") { "${it.message.sourceActor.html()} → ${it.message.destinationActor.html()}: ${it.message.messageType.html()} [${it.message.transport}]" }
        val rows = messages.flatMap { message ->
            message.observations.map { observation ->
                "<tr><td>${observation.recordedAt}</td><td>${message.message.messageType.html()}</td><td>${observation.actor.html()}</td><td>${observation.phase}</td><td>${observation.status.html()}</td><td>${observation.retry}</td><td>${(observation.error ?: "").html()}</td><td>${observation.recordedAt - message.message.sentAt}</td><td>${message.message.payloadHash.html()}</td></tr>"
            }
        }.joinToString("")
        val quorum = messages.filter { it.message.messageType.contains("Stamp", true) || it.message.messageType.contains("Payment", true) }
            .joinToString("") { "<li>${it.message.messageType.html()}: ${it.observations.lastOrNull()?.status?.html() ?: "missing"}</li>" }
        return page(
            "Trace ${cached.summary.traceId}",
            "<h1>Trace ${cached.summary.traceId.html()}</h1><nav><a href='/'>Overview</a> · <a href='/issues'>Issues</a> · <a href='/traces'>Traces</a></nav><p><a href='/deals/${deploymentId.url()}/${cached.summary.dealId?.url()}'>Deal</a> · source ${cached.source.html()} · refreshed ${cached.refreshedAt}</p>" +
                "<p>${cached.summary.messageCount} messages, ${cached.summary.observationCount} observations, ${cached.summary.errorCount} errors, ${cached.summary.retryCount} retries, complete=${cached.summary.complete}</p>" +
                "<h2>Actor flow graph</h2><pre>$sequence</pre><h2>Quorum message progress</h2><ul>$quorum</ul>" +
                "<h2>Phase timeline and latency</h2><table><tr><th>Time</th><th>Message</th><th>Actor</th><th>Phase</th><th>Status</th><th>Retry</th><th>Error</th><th>Duration</th><th>Payload hash</th></tr>$rows</table>",
        )
    }

    private fun page(title: String, body: String): String = """<!doctype html>
<html><head><meta charset="utf-8"><meta http-equiv="refresh" content="30"><title>${title.html()}</title><style>
body{font:14px system-ui,sans-serif;max-width:1500px;margin:2rem auto;padding:0 1rem;background:#000;color:#00ff66}table{border-collapse:collapse;width:100%;margin-bottom:1.5rem}td,th{border:1px solid #004d26;padding:.35rem;text-align:left;vertical-align:top}pre{white-space:pre-wrap;overflow-wrap:anywhere;background:#001a0d;color:inherit;padding:1rem}dd{margin-bottom:.4rem;overflow-wrap:anywhere}dt{font-weight:bold}a{color:#66ff99}input,select{padding:.3rem;background:#000;color:#00ff66;border:1px solid #00ff66}button{padding:.3rem;background:#001a0d;color:#00ff66;border:1px solid #00ff66}
</style></head><body>$body</body></html>"""

    private fun String.html(): String = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
    private fun String.url(): String = URLEncoder.encode(this, Charsets.UTF_8)
    private fun String.link(path: String): String = "<a href='$path'>${html()}</a>"
}

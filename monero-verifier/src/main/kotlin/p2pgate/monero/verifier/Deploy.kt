package p2pgate.monero.verifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.ergoplatform.appkit.Address
import org.ergoplatform.sdk.ErgoToken
import org.ergoplatform.appkit.RestApiErgoClient
import org.ergoplatform.appkit.impl.ErgoTreeContract
import org.ergoplatform.appkit.impl.InputBoxImpl
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.ContractParams
import sigmastate.crypto.DLogProtocol
import java.io.File
import java.math.BigInteger
import java.security.SecureRandom

/**
 * The phase-1 deployment CLI (`phase-1-deployment.md` §1): key ceremony
 * (`keygen`), the one-transaction oracle mint (`deploy-oracle`), and the
 * public-config printer (`print-config`). Run via
 * `./gradlew :monero-verifier:deploy --args="<subcommand> ..."`.
 *
 * `deploy-oracle` mints the oracle NFT and creates the oracle box in a single
 * signed transaction: output 0 is the oracle box (the compiled `oracle.es`
 * tree, `tokens(0) = (NFT, 1)`, 0.01 ERG — [Poster.NOMINAL_BOX_VALUE_NANO_ERG],
 * the poster's top-up target), the miner fee is
 * [Poster.MINER_FEE_NANO_ERG], and change returns to the operator. Two
 * deliberate deviations from `phase-1-deployment.md` §1.2 (recorded here
 * because the spec predates the as-built poster): output 1 is a poster-funding
 * box (0.1 ERG by default, `--poster-funding` overrides) at the oracle key's
 * P2PK address — the as-built [Poster]
 * tops the oracle box up from oracle-key inputs ([MainKt]'s `fundingAddress`,
 * [ExplorerErgoChain]'s funding boxes), so the deploy pre-funds that path —
 * and the change output is added by the appkit builder (`sendChangeTo`)
 * rather than constructed explicitly.
 *
 * The minted token's id is the first input box's id (the Ergo token-issuance
 * rule), so `ORACLE_NFT_ID` is whatever box the selector happened to pick
 * first; that is why the selection order is deterministic (explorer order).
 *
 * Passphrases never arrive as CLI arguments (they would land in shell history
 * and `ps`): `keygen`/`deploy-oracle` read `ORACLE_KEYSTORE_PASS` /
 * `OPERATOR_KEYSTORE_PASS` by `--label`, falling back to a console prompt;
 * `print-config` honours `--passphrase-env`.
 */
fun main(args: Array<String>) {
    try {
        Deploy.run(args)
    } catch (e: IllegalArgumentException) {
        System.err.println("error: ${e.message}")
        kotlin.system.exitProcess(1)
    }
}

object Deploy {

    internal const val ORACLE_PASS_ENV = "ORACLE_KEYSTORE_PASS"
    internal const val OPERATOR_PASS_ENV = "OPERATOR_KEYSTORE_PASS"

    /** Poster-funding output of `deploy-oracle`: 0.1 ERG at the oracle key's P2PK. */
    internal const val POSTER_FUNDING_NANO_ERG = 100_000_000L

    /**
     * Deploy fee: 2× the protocol minimum. The first live run's 0.001 ERG
     * mint tx sat 15+ minutes in the mempool and was evicted unconfirmed
     * (2026-10-26) — the small premium buys miner preference for a
     * one-shot-per-deployment transaction.
     */
    internal const val DEPLOY_MINER_FEE_NANO_ERG = 2_000_000L

    private const val DEFAULT_EXPLORER_URL = "https://api.ergoplatform.com"
    private const val CONFIRM_POLL_MS = 10_000L
    private const val CONFIRM_TIMEOUT_MS = 1_200_000L
    private val DESCRIPTOR_KEYS = setOf("ORACLE_NFT_ID", "ORACLE_BOX_ID", "ORACLE_ERGO_TREE_HEX")

    private val curve = CustomNamedCurves.getByName("secp256k1")
    private val domain = ECDomainParameters(curve.curve, curve.g, curve.n, curve.h)

    /** The secp256k1 group order n — [validateScalar]'s upper bound. */
    internal val groupOrder: BigInteger get() = domain.n

    // ------------------------------------------------------------------ keygen

    /**
     * A fresh secp256k1 secret must land in `[1, n)` (`phase-1-deployment.md`
     * §1.1; p2pgate's `DevOracle` treats the same range as valid).
     */
    internal fun validateScalar(secret: BigInteger) {
        require(secret.signum() > 0) { "secret must be positive — 0 is not a valid secp256k1 scalar" }
        require(secret < domain.n) { "secret must be below the secp256k1 group order" }
    }

    /** Compressed 33-byte secp256k1 public key of [secret] (DevOracle.publicKey's approach). */
    internal fun publicKey(secret: BigInteger): ByteArray = domain.g.multiply(secret).normalize().getEncoded(true)

    /** The unsigned 32-byte encoding [Keystore] stores; rejects secrets that do not fit. */
    internal fun scalarBytes(secret: BigInteger): ByteArray {
        validateScalar(secret)
        val bytes = secret.toByteArray()
        return when {
            bytes.size == Keystore.SECRET_BYTES -> bytes
            bytes.size == Keystore.SECRET_BYTES + 1 && bytes[0].toInt() == 0 ->
                bytes.copyOfRange(1, bytes.size)
            else -> throw IllegalArgumentException("secret does not fit in ${Keystore.SECRET_BYTES} bytes")
        }
    }

    /** The key's mainnet P2PK Ergo address ([MainKt]'s derivation). */
    internal fun p2pkAddress(secret: BigInteger): Address =
        Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(secret).publicImage(), Poster.NETWORK_TYPE)

    /** Draws 32 bytes until one lands in `[1, n)` — the rejection is vanishingly rare. */
    internal fun generateSecret(random: SecureRandom): BigInteger {
        val bytes = ByteArray(Keystore.SECRET_BYTES)
        while (true) {
            random.nextBytes(bytes)
            val candidate = BigInteger(1, bytes)
            if (runCatching { validateScalar(candidate) }.isSuccess) return candidate
        }
    }

    /** A generated key plus its public face; the secret stays out of [toString]. */
    internal class KeyMaterial(
        val secret: BigInteger,
        val publicKeyBytes: ByteArray,
        val address: Address,
    )

    /** What `keygen` runs: generate, seal into [file], return the public face. */
    internal fun storeKey(file: File, passphrase: CharArray, random: SecureRandom, overwrite: Boolean): KeyMaterial {
        val secret = generateSecret(random)
        Keystore.write(file, passphrase, scalarBytes(secret), overwrite = overwrite)
        return KeyMaterial(secret, publicKey(secret), p2pkAddress(secret))
    }

    // --------------------------------------------------------------- deploy

    /**
     * `oracle.es` compiled with the oracle key and NFT id — the serialized
     * proposition behind `ORACLE_ERGO_TREE_HEX` (§1.2; the verifier's
     * [Poster] is configured with the hex and never compiles scripts itself).
     */
    internal fun compileOracleTree(oraclePublicKey: ByteArray, oracleNftId: ByteArray) =
        ContractCompiler.compileResource(
            "oracle.es",
            mapOf(
                "ORACLE_NFT_ID" to ConstValue.Bytes(oracleNftId),
                "ORACLE_KEY" to ConstValue.Bytes(oraclePublicKey),
            ),
            networkPrefix = ContractParams.NETWORK_PREFIX_MAINNET,
        )

    /** Inputs must cover the oracle box, the poster funding box, the miner fee, and min change. */
    internal fun requiredNanoErg(
        posterFundingNanoErg: Long = POSTER_FUNDING_NANO_ERG,
        boxNanoErg: Long = Poster.NOMINAL_BOX_VALUE_NANO_ERG,
    ): Long =
        boxNanoErg + posterFundingNanoErg +
            DEPLOY_MINER_FEE_NANO_ERG + Poster.MIN_CHANGE_NANO_ERG

    /** The deployment descriptor written to `--out` and consumed by `print-config`. */
    internal data class OracleDeployment(
        val oracleNftIdHex: String,
        val oracleBoxIdHex: String,
        val oracleErgoTreeHex: String,
    )

    internal fun descriptorText(d: OracleDeployment): String =
        "ORACLE_NFT_ID=${d.oracleNftIdHex}\n" +
            "ORACLE_BOX_ID=${d.oracleBoxIdHex}\n" +
            "ORACLE_ERGO_TREE_HEX=${d.oracleErgoTreeHex}\n"

    /** Writes the descriptor via a sibling temp file, owner-only before the first byte. */
    internal fun writeDescriptor(file: File, deployment: OracleDeployment) {
        file.parentFile?.let { dir ->
            if (!dir.isDirectory && dir.mkdirs()) restrictToOwner(dir)
        }
        val temp = File(file.parentFile ?: File("."), "${file.name}.tmp")
        temp.createNewFile()
        restrictToOwner(temp)
        temp.writeText(descriptorText(deployment))
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }

    /** The inverse of [descriptorText]; strict about keys, lengths, and hex. */
    internal fun parseDescriptor(text: String): OracleDeployment {
        val values = mutableMapOf<String, String>()
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            require(eq > 0) { "malformed deployment descriptor line: '$trimmed'" }
            val key = trimmed.substring(0, eq)
            require(key in DESCRIPTOR_KEYS) { "unknown deployment descriptor key '$key'" }
            values[key] = trimmed.substring(eq + 1).trim()
        }
        fun requiredHex(key: String, bytes: Int?): String {
            val value = values[key] ?: throw IllegalArgumentException("deployment descriptor is missing $key")
            if (bytes != null) {
                require(value.length == bytes * 2) { "$key must be ${bytes * 2} hex chars, got ${value.length}" }
            } else {
                require(value.isNotEmpty() && value.length % 2 == 0) { "$key must be non-empty even-length hex" }
            }
            hexToBytes(value)
            return value.lowercase()
        }
        return OracleDeployment(
            oracleNftIdHex = requiredHex("ORACLE_NFT_ID", 32),
            oracleBoxIdHex = requiredHex("ORACLE_BOX_ID", 32),
            oracleErgoTreeHex = requiredHex("ORACLE_ERGO_TREE_HEX", null),
        )
    }

    // -------------------------------------------------------------------- CLI

    fun run(args: Array<String>) {
        require(args.isNotEmpty()) { usage() }
        val rest = args.drop(1)
        when (args[0]) {
            "keygen" -> keygen(parseArgs(rest))
            "deploy-oracle" -> deployOracle(parseArgs(rest))
            "print-config" -> printConfig(parseArgs(rest))
            "help", "--help", "-h" -> println(usage())
            else -> throw IllegalArgumentException("unknown command '${args[0]}'\n${usage()}")
        }
    }

    private fun keygen(args: Args) {
        val keystore = File(args.required("keystore"))
        val label = args.required("label")
        require(label == "oracle" || label == "operator") { "--label must be oracle or operator, got '$label'" }
        val envName = if (label == "oracle") ORACLE_PASS_ENV else OPERATOR_PASS_ENV
        val key = try {
            storeKey(keystore, passphrase(label, envName), SecureRandom(), overwrite = args.flag("force"))
        } catch (e: Keystore.UnlockFailed) {
            throw IllegalArgumentException(e.message)
        }
        println("label: $label")
        println("public-key: ${key.publicKeyBytes.toHex()}")
        println("address: ${key.address}")
    }

    private fun deployOracle(args: Args) {
        val operatorFile = File(args.required("operator-keystore"))
        val oracleFile = File(args.required("oracle-keystore"))
        val nodeUrl = args.required("node-url").removeSuffix("/")
        val chainSource = when ((args.optional("chain-source") ?: "explorer").lowercase()) {
            "explorer" -> ErgoChainSource.EXPLORER
            "node" -> ErgoChainSource.NODE
            else -> throw IllegalArgumentException("--chain-source must be explorer or node")
        }
        val explorerUrl = (args.optional("explorer-url") ?: DEFAULT_EXPLORER_URL).removeSuffix("/")
        val outFile = File(args.optional("out") ?: "./oracle-deployment.env")
        val posterFunding = args.optional("poster-funding")?.toLongOrNull()
            ?.also { require(it >= Poster.MIN_CHANGE_NANO_ERG) { "--poster-funding must be at least ${Poster.MIN_CHANGE_NANO_ERG} nanoERG" } }
            ?: POSTER_FUNDING_NANO_ERG
        val boxValue = args.optional("box-value")?.toLongOrNull()
            ?.also { require(it >= Poster.MIN_CHANGE_NANO_ERG) { "--box-value must be at least ${Poster.MIN_CHANGE_NANO_ERG} nanoERG" } }
            ?: Poster.NOMINAL_BOX_VALUE_NANO_ERG

        val operatorSecret = loadSecret(operatorFile, "operator", OPERATOR_PASS_ENV)
        val oracleSecret = loadSecret(oracleFile, "oracle", ORACLE_PASS_ENV)
        val operatorAddress = p2pkAddress(operatorSecret)

        val client = HttpClient(CIO)
        try {
            // Recovery path (`--nft-id`): a previous deploy may have minted and
            // confirmed while this CLI timed out waiting for the explorer.
            // The oracle box lives at the P2S address of the compiled tree
            // (NOT the oracle key's P2PK address), so it cannot be found by
            // address — locate it by token id instead and only (re)write the
            // descriptor.
            args.optional("nft-id")?.let { nftIdIn ->
                val nftHex = nftIdIn.lowercase()
                require(nftHex.length == 64) { "--nft-id must be 32 bytes of hex, got '${nftIdIn.length / 2}' bytes" }
                val treeHex = compileOracleTree(publicKey(oracleSecret), hexToBytes(nftHex)).bytes().toHex()
                val boxId = runCatching {
                    runBlocking { findOracleBox(client, chainSource, nodeUrl, explorerUrl, nftHex, treeHex) }
                }.getOrNull()
                    ?: throw IllegalArgumentException(
                        "no unspent box carrying $nftHex with the compiled oracle tree — " +
                            "run without --nft-id to mint a fresh oracle box",
                    )
                val deployment = OracleDeployment(nftHex, boxId.lowercase(), treeHex)
                writeDescriptor(outFile, deployment)
                println("recorded existing deployment — oracle box $boxId carries NFT $nftHex")
                print(descriptorText(deployment))
                return
            }

            val inputs = runBlocking {
                fetchFundingBoxes(client, chainSource, nodeUrl, explorerUrl, operatorAddress.toString(), posterFunding, boxValue)
            }
            val nftIdHex = inputs.first().boxId.lowercase()
            val tree = compileOracleTree(publicKey(oracleSecret), hexToBytes(nftIdHex))
            val treeHex = tree.bytes().toHex()
            val ergoClient = if (chainSource == ErgoChainSource.NODE) {
                RestApiErgoClient.createWithoutExplorer(nodeUrl, Poster.NETWORK_TYPE, "")
            } else {
                RestApiErgoClient.create(nodeUrl, Poster.NETWORK_TYPE, "", explorerUrl)
            }
            val txId = ergoClient.execute { ctx ->
                val builder = ctx.newTxBuilder()
                val oracleOut = builder.outBoxBuilder()
                    .value(boxValue)
                    .contract(ErgoTreeContract(tree, Poster.NETWORK_TYPE))
                    .tokens(ErgoToken(nftIdHex, 1))
                    .creationHeight(ctx.height)
                    .build()
                val fundingOut = builder.outBoxBuilder()
                    .value(posterFunding)
                    .contract(ErgoTreeContract(p2pkAddress(oracleSecret).ergoAddress.script(), Poster.NETWORK_TYPE))
                    .creationHeight(ctx.height)
                    .build()
                val unsigned = builder
                    .addInputs(*inputs.map { InputBoxImpl(it.toErgoBox()) }.toTypedArray())
                    .addOutputs(oracleOut, fundingOut)
                    .fee(DEPLOY_MINER_FEE_NANO_ERG)
                    .sendChangeTo(operatorAddress)
                    .build()
                val signed = ctx.newProverBuilder().withDLogSecret(operatorSecret).build().sign(unsigned)
                ctx.sendTransaction(signed)
            }
            println("mint-tx-id: $txId")
            val boxId = awaitOracleBox(client, chainSource, nodeUrl, explorerUrl, nftIdHex, treeHex)
            val deployment = OracleDeployment(nftIdHex, boxId.lowercase(), treeHex)
            writeDescriptor(outFile, deployment)
            print(descriptorText(deployment))
        } finally {
            client.close()
        }
    }

    private fun printConfig(args: Args) {
        val keystore = File(args.required("keystore"))
        val envName = args.optional("passphrase-env") ?: ORACLE_PASS_ENV
        val secret = loadSecret(keystore, keystore.name, envName)
        println("keystore: ${keystore.name}")
        println("public-key: ${publicKey(secret).toHex()}")
        println("address: ${p2pkAddress(secret)}")
        args.optional("deployment")?.let { file ->
            val d = parseDescriptor(File(file).readText())
            print(descriptorText(d))
        }
    }

    // --------------------------------------------------------------- internals

    /**
     * The operator's token-free unspent boxes, smallest-first not applied —
     * explorer order is kept so the first input (the future NFT id) is
     * deterministic — accumulating until [requiredNanoErg] is covered.
     */
    private suspend fun fetchFundingBoxes(
        client: HttpClient,
        source: ErgoChainSource,
        nodeUrl: String,
        explorerUrl: String,
        address: String,
        posterFundingNanoErg: Long,
        boxNanoErg: Long,
    ): List<ErgoBoxData> {
        val path = if (source == ErgoChainSource.NODE) {
            "$nodeUrl/blockchain/box/unspent/byAddress/$address"
        } else {
            "$explorerUrl/api/v1/boxes/unspent/byAddress/$address"
        }
        val boxes = parseBoxList(client.get(path).bodyAsText()).filter { it.tokens.isEmpty() }
        val needed = requiredNanoErg(posterFundingNanoErg, boxNanoErg)
        val selected = mutableListOf<ErgoBoxData>()
        var total = 0L
        for (box in boxes) {
            selected += box
            total += box.value
            if (total >= needed) return selected
        }
        throw IllegalArgumentException(
            "operator address $address holds $total nanoERG across ${boxes.size} token-free boxes; " +
                "$needed nanoERG needed (oracle box + poster funding + fee + min change)",
        )
    }

    /**
     * Polls the explorer until an unspent box carrying [nftIdHex] with the
     * compiled [treeHex] appears (the recreated oracle box, §1.2 step 5);
     * gives up after [CONFIRM_TIMEOUT_MS].
     */
    private fun awaitOracleBox(
        client: HttpClient,
        source: ErgoChainSource,
        nodeUrl: String,
        explorerUrl: String,
        nftIdHex: String,
        treeHex: String,
    ): String {
        val deadline = System.currentTimeMillis() + CONFIRM_TIMEOUT_MS
        var attempt = 0
        while (true) {
            attempt++
            val boxId = runCatching {
                runBlocking { findOracleBox(client, source, nodeUrl, explorerUrl, nftIdHex, treeHex) }
            }
                .onFailure { System.err.println("oracle-box poll attempt $attempt: ${it.message}") }
                .getOrNull()
            if (boxId != null) return boxId
            if (System.currentTimeMillis() >= deadline) {
                throw IllegalArgumentException(
                    "no unspent box carrying $nftIdHex with the compiled oracle tree appeared within " +
                        "${CONFIRM_TIMEOUT_MS / 60_000} minutes — check the mint transaction on the explorer",
                )
            }
            System.err.println("waiting for the oracle box to appear on the explorer (attempt $attempt)...")
            Thread.sleep(CONFIRM_POLL_MS)
        }
    }

    private suspend fun findOracleBox(
        client: HttpClient,
        source: ErgoChainSource,
        nodeUrl: String,
        explorerUrl: String,
        nftIdHex: String,
        treeHex: String,
    ): String? {
        val path = if (source == ErgoChainSource.NODE) {
            "$nodeUrl/blockchain/box/unspent/byTokenId/$nftIdHex"
        } else {
            "$explorerUrl/api/v1/boxes/unspent/byTokenId/$nftIdHex"
        }
        return parseBoxList(client.get(path).bodyAsText())
            .firstOrNull { it.ergoTreeHex.equals(treeHex, ignoreCase = true) }
            ?.boxId
    }

    private fun loadSecret(file: File, label: String, envName: String): BigInteger {
        if (!file.isFile) throw IllegalArgumentException("no keystore at ${file.path}")
        val bytes = try {
            Keystore.readSecret(file, passphrase(label, envName))
        } catch (e: Keystore.UnlockFailed) {
            throw IllegalArgumentException(e.message)
        }
        return BigInteger(1, bytes)
    }

    /** Env var first, console fallback; the env var exists so headless runs work at all. */
    private fun passphrase(label: String, envName: String): CharArray {
        System.getenv(envName)?.takeIf { it.isNotEmpty() }?.let { return it.toCharArray() }
        val console = System.console()
            ?: throw IllegalArgumentException(
                "$envName is not set and there is no console — export $envName for the $label keystore " +
                    "(never pass a passphrase on the command line)",
            )
        return console.readPassword("$envName ($label keystore): ")
    }

    /** `chmod 600` (directories `700`) where the platform supports it; a no-op elsewhere. */
    private fun restrictToOwner(file: File) {
        runCatching {
            val perms = java.nio.file.attribute.PosixFilePermissions.fromString(
                if (file.isDirectory) "rwx------" else "rw-------",
            )
            java.nio.file.Files.setPosixFilePermissions(file.toPath(), perms)
        }
    }

    internal class Args(val options: Map<String, String>, val flags: Set<String>) {
        fun required(name: String): String =
            options[name] ?: throw IllegalArgumentException("missing --$name")

        fun optional(name: String): String? = options[name]

        fun flag(name: String): Boolean = name in flags
    }

    internal fun parseArgs(args: List<String>): Args {
        val options = LinkedHashMap<String, String>()
        val flags = mutableSetOf<String>()
        var i = 0
        while (i < args.size) {
            val key = args[i]
            require(key.startsWith("--")) { "bad arguments: ${args.joinToString(" ")}" }
            val name = key.removePrefix("--")
            if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                options[name] = args[i + 1]
                i += 2
            } else {
                flags += name
                i += 1
            }
        }
        return Args(options, flags)
    }

    private fun usage(): String = """
        usage:
          keygen --keystore <path> --label oracle|operator [--force]
          deploy-oracle --operator-keystore <path> --oracle-keystore <path> --node-url <url> [--chain-source explorer|node] [--explorer-url <url>] [--out <path>] [--poster-funding <nanoErg>] [--box-value <nanoErg>] [--nft-id <hex>]
          print-config --keystore <path> [--passphrase-env NAME] [--deployment <file>]
    """.trimIndent()
}

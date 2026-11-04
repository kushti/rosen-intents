package p2pgate.monero.verifier

import org.ergoplatform.sdk.JavaHelpers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `phase-1-deployment.md` §1.4: the offline-testable half of the deploy
 * tooling — keygen scalar validation and the keystore round-trip, the
 * `oracle.es` substitution path, and the deployment descriptor format. The
 * tx-building half is exercised on-chain (§3), never mocked.
 */
class DeploySpec {

    private val passphrase = "deploy-spec-passphrase".toCharArray()

    @Test
    fun `keygen rejects 0 and the group order, accepts n minus 1`() {
        assertFailsWith<IllegalArgumentException> { Deploy.validateScalar(BigInteger.ZERO) }
        assertFailsWith<IllegalArgumentException> { Deploy.validateScalar(Deploy.groupOrder) }
        Deploy.validateScalar(Deploy.groupOrder.subtract(BigInteger.ONE))
    }

    @Test
    fun `keygen writes a keystore that round-trips to the same public key`(@TempDir dir: File) {
        val file = File(dir, "oracle.keystore")
        val key = Deploy.storeKey(file, passphrase, SecureRandom(), overwrite = false)
        val secret = Keystore.readSecret(file, passphrase)
        assertEquals(Keystore.SECRET_BYTES, secret.size)
        assertTrue(key.publicKeyBytes.contentEquals(Deploy.publicKey(BigInteger(1, secret))))
        assertEquals(Deploy.p2pkAddress(BigInteger(1, secret)).toString(), key.address.toString())
    }

    @Test
    fun `an existing keystore is not overwritten without force`(@TempDir dir: File) {
        val file = File(dir, "operator.keystore")
        Deploy.storeKey(file, passphrase, SecureRandom(), overwrite = false)
        assertFailsWith<Keystore.UnlockFailed> {
            Deploy.storeKey(file, passphrase, SecureRandom(), overwrite = false)
        }
    }

    @Test
    fun `compileOracleTree matches a direct compile and the hex parses back`() {
        val nftId = ByteArray(32) { (it * 13 + 1).toByte() }
        val pubkey = TestSupport.publicKey(TestSupport.ORACLE_SECRET)
        val direct = ContractCompiler.compileResource(
            "oracle.es",
            mapOf(
                "ORACLE_NFT_ID" to ConstValue.Bytes(nftId),
                "ORACLE_KEY" to ConstValue.Bytes(pubkey),
            ),
        )
        val treeHex = Deploy.compileOracleTree(pubkey, nftId).bytes().toHex()
        assertEquals(direct.bytes().toHex(), treeHex)
        assertTrue(direct.bytes().contentEquals(JavaHelpers.decodeStringToErgoTree(treeHex).bytes()))
    }

    @Test
    fun `the descriptor round-trips and lands rw-------`(@TempDir dir: File) {
        val file = File(dir, "deploy/oracle-deployment.env")
        val deployment = Deploy.OracleDeployment(
            oracleNftIdHex = "ab".repeat(32),
            oracleBoxIdHex = "cd".repeat(32),
            oracleErgoTreeHex = TestSupport.oracleTreeHex,
        )
        Deploy.writeDescriptor(file, deployment)
        assertEquals(deployment, Deploy.parseDescriptor(file.readText()))
        val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
        assertEquals("rw-------", perms)
    }

    @Test
    fun `the funding requirement includes both outputs, fee and minimum change`() {
        assertEquals(113_000_000L, Deploy.requiredNanoErg(100_000_000L, 10_000_000L))
        assertEquals(63_000_000L, Deploy.requiredNanoErg(50_000_000L, 10_000_000L))
    }

    @Test
    fun `parseDescriptor rejects a truncated box id`() {
        val text = "ORACLE_NFT_ID=${"ab".repeat(32)}\n" +
            "ORACLE_BOX_ID=${"cd".repeat(31)}\n" +
            "ORACLE_ERGO_TREE_HEX=00abcd\n"
        assertFailsWith<IllegalArgumentException> { Deploy.parseDescriptor(text) }
    }
}

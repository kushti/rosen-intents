package p2pgate.rosen.operator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RosenRealMoneroNegativeCheckTest {
    @Test
    fun `proof mutations leave the original unchanged and produce distinct variants`() {
        val original = "InProofV2BVA8jgmejwvi9pPsKK8KTWM4mH7g7mneL69dLrB2fgtSQ639SUEc6dWYeZZ3y3SyNY8h1BkJwYHqnRQwkuZBauBpFHpLFrtzURNhu6AQYWAfdqhZ5vGRrLDyzjYL1ArZHQe6"
        val substituted = substituteMoneroProofCharacter(original)
        val truncated = truncateMoneroProof(original)

        assertEquals(original.length, substituted.length)
        assertEquals(original.dropLast(1), substituted.dropLast(1))
        assertFalse(substituted.last() == original.last())
        assertEquals(original.dropLast(1), truncated)
        assertTrue(substituted.startsWith("InProofV2"))
        assertTrue(original.endsWith("e6"))
    }
}

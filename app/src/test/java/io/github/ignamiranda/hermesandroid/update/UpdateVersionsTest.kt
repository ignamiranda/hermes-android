package io.github.ignamiranda.hermesandroid.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The version matrix for this project's scheme: four numeric components, revision counting
 * upward. A tag that does not parse is never newer, which is also the safety rule that keeps a
 * foreign or malformed release from prompting an update.
 */
class UpdateVersionsTest {

    private val installed = AppVersion.parse("1.0.0.7")!!

    private fun assertNewer(candidate: String) {
        val version = UpdateVersions.newerRelease(installed.toString(), candidate)
        assertNotNull("expected $candidate to be newer than $installed", version)
        assertTrue("parsed version must round-trip: $candidate", version == AppVersion.parse(candidate))
    }

    private fun assertNotNewer(candidate: String) {
        assertNull(
            "expected $candidate not to be newer than $installed",
            UpdateVersions.newerRelease(installed.toString(), candidate),
        )
    }

    @Test
    fun `an equal version is not newer`() {
        assertNotNewer("1.0.0.7")
        assertNotNewer("v1.0.0.7")
        assertFalse(AppVersion(1, 0, 0, 7).isNewerThan(installed))
    }

    @Test
    fun `a newer major is newer`() {
        assertNewer("2.0.0.0")
        assertNewer("10.0.0.0")
    }

    @Test
    fun `a newer minor is newer`() {
        assertNewer("1.1.0.7")
        assertNewer("1.10.0.0")
    }

    @Test
    fun `a newer patch is newer`() {
        assertNewer("1.0.1.0")
        assertNewer("1.0.99.0")
    }

    @Test
    fun `a newer revision is newer`() {
        assertNewer("1.0.0.8")
        assertNewer("1.0.0.137")
    }

    @Test
    fun `revision compares numerically, so 10 outranks 9`() {
        val nine = AppVersion.parse("1.0.0.9")!!
        val ten = AppVersion.parse("1.0.0.10")!!
        assertTrue("1.0.0.10 must outrank 1.0.0.9", ten.isNewerThan(nine))
        assertFalse("1.0.0.9 must not outrank 1.0.0.10", nine.isNewerThan(ten))
        assertEquals(1, ten.compareTo(nine))
    }

    @Test
    fun `comparison is component-wise, not lexical`() {
        assertTrue(AppVersion.parse("1.10.0.1")!!.isNewerThan(AppVersion.parse("1.9.0.99")!!))
        assertTrue(AppVersion.parse("1.0.10.0")!!.isNewerThan(AppVersion.parse("1.0.9.0")!!))
        assertTrue(AppVersion.parse("10.0.0.0")!!.isNewerThan(AppVersion.parse("9.99.99.999")!!))
    }

    @Test
    fun `an older major minor patch or revision is not newer`() {
        assertNotNewer("0.9.99.999")
        assertNotNewer("1.0.0.6")
        assertNotNewer("1.0.0.0")
        assertNotNewer("0.0.0.1")
    }

    @Test
    fun `a tag without a revision is malformed and never newer`() {
        // The pipeline always publishes four components (docs/release.md); three is not this
        // project's scheme and must not be guessed at.
        assertNull(AppVersion.parse("1.0.0"))
        assertNull(AppVersion.parse("v1.0.0"))
        assertNotNewer("1.0.0")
        assertNotNewer("v2.0.0")
    }

    @Test
    fun `malformed tags are never newer`() {
        listOf(
            "1.0.0.",
            ".1.0.0.7",
            "1..0.7",
            "1.0.0.11-rc1",
            "1.0.0.11+build",
            "1.0.0.x",
            "1.0.0.-1",
            "1.0.0. 8",
            "1.0.0.11.2",
            "one.two.three.four",
            "",
            "   ",
            "v",
            "vv1.0.0.11",
        ).forEach { raw ->
            assertNull("expected $raw to be rejected", AppVersion.parse(raw))
            assertNotNewer(raw)
        }
    }

    @Test
    fun `a missing or malformed installed version cannot produce a newer release`() {
        assertNull(UpdateVersions.newerRelease(null, "1.0.0.11"))
        assertNull(UpdateVersions.newerRelease("", "1.0.0.11"))
        assertNull(UpdateVersions.newerRelease("1.0.0", "1.0.0.11"))
        assertNull(UpdateVersions.newerRelease("1.0.0.7", null))
        assertNull(UpdateVersions.newerRelease("1.0.0.7", "not-a-version"))
    }

    @Test
    fun `the v prefix and surrounding whitespace are tolerated`() {
        assertEquals(AppVersion(1, 0, 0, 11), AppVersion.parse("v1.0.0.11"))
        assertEquals(AppVersion(1, 0, 0, 11), AppVersion.parse("V1.0.0.11"))
        assertEquals(AppVersion(1, 0, 0, 11), AppVersion.parse(" 1.0.0.11 "))
        assertEquals("1.0.0.11", AppVersion.parse("v1.0.0.11").toString())
    }
}

package io.github.ignamiranda.hermesandroid.proxy

import io.github.ignamiranda.hermesandroid.fakegateway.FakeGateway
import io.github.ignamiranda.hermesandroid.gateway.GatewayStore
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrlResult
import io.github.ignamiranda.hermesandroid.gateway.InMemoryKeyValueStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/**
 * The bundle ↔ gateway version policy, against the fake gateway and an in-memory flag store: it
 * warns once per gateway, says nothing when it cannot honestly compare, and never refuses anything.
 */
class VersionMismatchTest {

    private lateinit var gateway: FakeGateway
    private lateinit var client: GatewayClient
    private lateinit var flags: InMemoryKeyValueStore
    private lateinit var guard: VersionMismatch

    @Before
    fun setUp() {
        gateway = FakeGateway(version = "1.2.0").also { it.start() }
        client = GatewayClient(GatewayStore(InMemoryKeyValueStore()))
        flags = InMemoryKeyValueStore()
        guard = VersionMismatch(client, BundledVersion.Known("1.0.0", "test"), flags)
    }

    @After
    fun tearDown() {
        runCatching { gateway.stop() }
    }

    @Test
    fun `a different gateway version warns once for that gateway`() {
        val first = guard.check(gatewayUrl())
        assertTrue("expected a warning, was $first", first is VersionOutcome.Warned)
        val notice = (first as VersionOutcome.Warned).notice
        assertEquals("1.0.0", notice.bundledVersion)
        assertEquals("1.2.0", notice.gatewayVersion)
        assertEquals(gateway.origin, notice.gateway)
        assertTrue("the sentence should name both versions: ${notice.message}", notice.message.contains("1.0.0"))
        assertTrue(notice.message.contains("1.2.0"))

        assertEquals("the second check must be silent", VersionOutcome.AlreadyWarned, guard.check(gatewayUrl()))
        // One key, keyed by the gateway, holding the pair that was already reported.
        assertEquals(
            mapOf("version_notice:" + gateway.origin to "1.0.0|1.2.0"),
            flags.snapshot(),
        )
    }

    @Test
    fun `a second gateway is a second warning`() {
        assertTrue(guard.check(gatewayUrl()) is VersionOutcome.Warned)
        val other = FakeGateway(version = "1.1.0").also { it.start() }
        try {
            val outcome = guard.check(when (val parsed = GatewayUrl.parse(other.origin)) {
                is GatewayUrlResult.Valid -> parsed.url
                is GatewayUrlResult.Invalid -> throw AssertionError("bad test URL")
            })
            assertTrue("a different gateway must get its own warning, was $outcome", outcome is VersionOutcome.Warned)
            assertEquals(2, flags.snapshot().size)
        } finally {
            other.stop()
        }
    }

    @Test
    fun `the same version is silent and writes no flag`() {
        val same = FakeGateway(version = "1.0.0").also { it.start() }
        try {
            val outcome = guard.check(when (val parsed = GatewayUrl.parse(same.origin)) {
                is GatewayUrlResult.Valid -> parsed.url
                is GatewayUrlResult.Invalid -> throw AssertionError("bad test URL")
            })
            assertEquals(VersionOutcome.SameVersion, outcome)
            assertTrue("nothing should be remembered for a match", flags.snapshot().isEmpty())
        } finally {
            same.stop()
        }
    }

    @Test
    fun `an unreachable gateway is not a mismatch and leaves no flag`() {
        val closed = ServerSocket(0).use { it.localPort }
        val outcome = guard.check(when (val parsed = GatewayUrl.parse("http://127.0.0.1:$closed")) {
            is GatewayUrlResult.Valid -> parsed.url
            is GatewayUrlResult.Invalid -> throw AssertionError("bad test URL")
        })
        assertTrue("expected an unreachable outcome, was $outcome", outcome is VersionOutcome.Unreachable)
        assertTrue(flags.snapshot().isEmpty())
    }

    @Test
    fun `an unknown bundled version skips the comparison without asking the gateway`() {
        val unknown = VersionMismatch(client, BundledVersion.Unknown("no version in the bundle"), flags)
        val outcome = unknown.check(gatewayUrl())
        assertEquals(VersionOutcome.Skipped("no version in the bundle"), outcome)
        assertTrue("the check must not call the gateway at all", gateway.recorder.all.isEmpty())
        assertTrue(flags.snapshot().isEmpty())
    }

    @Test
    fun `the health probe presents the gateway's own host`() {
        guard.check(gatewayUrl())
        val recorded = gateway.recorder.lastFor("/api/health")
            ?: throw AssertionError("the version check never asked /api/health")
        assertEquals("127.0.0.1:${gateway.port}", recorded.host)
    }

    private fun gatewayUrl(): GatewayUrl = when (val parsed = GatewayUrl.parse(gateway.origin)) {
        is GatewayUrlResult.Valid -> parsed.url
        is GatewayUrlResult.Invalid -> throw AssertionError("bad test URL: ${parsed.rejection}")
    }
}

/**
 * Where the app's idea of "the bundled Hermes release" comes from: the stager's release receipt
 * first, then the app's own version name, and never a guess.
 */
class BundledVersionReaderTest {

    @Test
    fun `the release receipt's upstream tag wins`() {
        val json = """{"upstreamTag": "v1.4.2", "versionName": "9.9.9.1"}"""
        val bundled = BundledVersionReader.read(
            openAsset = { name -> if (name == BundledVersionReader.RELEASE_INFO_ASSET) json.byteInputStream() else null },
            versionName = "9.9.9.1",
        )
        assertEquals(
            BundledVersion.Known("1.4.2", BundledVersionReader.SOURCE_RELEASE_INFO),
            bundled,
        )
    }

    @Test
    fun `a receipt without a tag falls back to the app's version name`() {
        val json = """{"upstreamTag": null, "versionName": "1.0.0.137"}"""
        val bundled = BundledVersionReader.read(
            openAsset = { json.byteInputStream() },
            versionName = "1.0.0.137",
        )
        assertEquals(
            BundledVersion.Known("1.0.0", BundledVersionReader.SOURCE_VERSION_NAME),
            bundled,
        )
    }

    @Test
    fun `the version name is hermes version plus shell revision`() {
        assertEquals("1.0.0", BundledVersionReader.upstreamVersion("1.0.0.137"))
        assertEquals("1.2.3", BundledVersionReader.upstreamVersion("v1.2.3"))
        assertNull(BundledVersionReader.upstreamVersion("1.0"))
        assertNull(BundledVersionReader.upstreamVersion("dev"))
        assertNull(BundledVersionReader.upstreamVersion(null))
    }

    @Test
    fun `with no asset and no version name the comparison is skipped, not guessed`() {
        val bundled = BundledVersionReader.read(openAsset = null, versionName = null)
        assertEquals(BundledVersion.Unknown(BundledVersionReader.NO_BUNDLED_VERSION), bundled)
    }

    @Test
    fun `an unreadable asset falls back instead of failing the app`() {
        val bundled = BundledVersionReader.read(
            openAsset = { _: String -> throw IllegalStateException("asset store unavailable") },
            versionName = "2.0.0.9",
        )
        assertEquals(BundledVersion.Known("2.0.0", BundledVersionReader.SOURCE_VERSION_NAME), bundled)
    }

    @Test
    fun `a receipt that is not json is ignored`() {
        val bundled = BundledVersionReader.read(
            openAsset = { "<html>not a receipt</html>".byteInputStream() },
            versionName = "1.0.0.3",
        )
        assertEquals(BundledVersion.Known("1.0.0", BundledVersionReader.SOURCE_VERSION_NAME), bundled)
    }
}

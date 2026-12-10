package io.github.ignamiranda.hermesandroid.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The no-nag policy: once the user dismisses a release it stays dismissed, and only a different
 * (necessarily newer, because it came from `releases/latest` and passed the version comparison)
 * release is offered again.
 */
class UpdateNagPolicyTest {

    private fun release(tag: String): LatestRelease {
        val version = AppVersion.parse(tag) ?: error("bad fixture tag $tag")
        return LatestRelease(
            tag = tag,
            version = version,
            htmlUrl = "https://github.com/ignamiranda/hermes-android/releases/tag/$tag",
            apkUrl = "https://github.com/ignamiranda/hermes-android/releases/download/$tag/hermes-android-${version}.apk",
        )
    }

    @Test
    fun `a release nobody dismissed is shown`() {
        val policy = UpdateNagPolicy(InMemoryUpdateStateStore())

        assertTrue(policy.shouldShow(release("v1.0.0.11")))
    }

    @Test
    fun `a dismissed release is not shown again`() {
        val store = InMemoryUpdateStateStore()
        val first = release("v1.0.0.11")

        UpdateNagPolicy(store).dismiss(first)

        assertFalse("the same release must stay dismissed", UpdateNagPolicy(store).shouldShow(first))
    }

    @Test
    fun `a different newer release is shown after an earlier dismissal`() {
        val policy = UpdateNagPolicy(InMemoryUpdateStateStore())
        policy.dismiss(release("v1.0.0.11"))

        assertTrue("a later release is news again", policy.shouldShow(release("v1.0.0.12")))
        assertTrue("a different upstream version is news again", policy.shouldShow(release("v1.0.1.11")))
    }

    @Test
    fun `the store holds exactly one tag and the latest dismissal wins`() {
        val store = InMemoryUpdateStateStore()
        val policy = UpdateNagPolicy(store)

        policy.dismiss(release("v1.0.0.11"))
        policy.dismiss(release("v1.0.0.12"))

        assertFalse(policy.shouldShow(release("v1.0.0.12")))
    }
}

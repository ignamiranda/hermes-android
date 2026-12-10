package io.github.ignamiranda.hermesandroid.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.github.ignamiranda.hermesandroid.R
import java.util.concurrent.Executors

/**
 * Remembers exactly one thing: the tag of the release the user has already dealt with.
 * An interface so the nag rules are ordinary JVM tests; `UpdatePrefs` supplies the
 * SharedPreferences implementation on device.
 */
interface UpdateStateStore {
    fun dismissedTag(): String?
    fun dismiss(tag: String)
}

/** [UpdateStateStore] over a plain map, for tests and for callers that want no persistence. */
class InMemoryUpdateStateStore(initialTag: String? = null) : UpdateStateStore {

    private var tag: String? = initialTag

    override fun dismissedTag(): String? = tag

    override fun dismiss(tag: String) {
        this.tag = tag
    }
}

/**
 * The no-nag rule: a release the user dismissed is not offered again, while a different (newer)
 * release still is. The check itself runs once per launch, so an undismissed banner does not
 * reappear on its own inside one launch.
 */
class UpdateNagPolicy(private val store: UpdateStateStore) {

    fun shouldShow(release: LatestRelease): Boolean = store.dismissedTag() != release.tag

    fun dismiss(release: LatestRelease) {
        store.dismiss(release.tag)
    }
}

/** Reads versionName from the installed package; the only Android part of the comparison. */
class PackageInstalledVersion(
    private val packageManager: PackageManager,
    private val packageName: String,
) : InstalledVersion {

    override fun versionName(): String? = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }
}

/**
 * The in-app update notice: check once per launch, and if GitHub Releases has a newer version,
 * add a non-blocking banner over the shell with one action — open the release page in the phone
 * browser — and a dismiss. The app never downloads or installs an update itself, and a dismissed
 * release stays dismissed for that tag.
 *
 * The check runs on a private thread and every failure is silent: no release, no network, a 404
 * from an empty Releases page, or an unreadable answer all leave the screen untouched.
 */
object UpdateNotice {

    /**
     * Starts the one check for this launch. Call from `onCreate`; it returns immediately and the
     * banner is added later on the UI thread only when a newer release is confirmed.
     */
    fun watch(activity: Activity) {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "hermes-update-check").apply { isDaemon = true }
        }
        executor.execute {
            val result = try {
                val installed = PackageInstalledVersion(activity.packageManager, activity.packageName)
                ReleaseCheck().checkBlocking(installed.versionName())
            } catch (t: Throwable) {
                UpdateCheckResult.CheckFailed
            }
            activity.runOnUiThread {
                val release = (result as? UpdateCheckResult.Newer)?.release
                if (release != null && !activity.isFinishing && !activity.isDestroyed) {
                    val nag = UpdateNagPolicy(UpdatePrefs.state(activity))
                    if (nag.shouldShow(release)) present(activity, release, nag)
                }
            }
            executor.shutdown()
        }
    }

    /**
     * Adds the banner to the activity's shell root. Call on the UI thread.
     *
     * Both actions clear the banner and remember the release: opening the release page means the
     * user has acted on it, and dismissing means they said no — neither should be asked again on
     * the next launch.
     */
    fun present(activity: Activity, release: LatestRelease, nag: UpdateNagPolicy) {
        val root = activity.findViewById<ViewGroup>(R.id.shell_root) ?: return
        if (root.findViewById<View>(R.id.update_notice) != null) return

        val banner = LayoutInflater.from(activity).inflate(R.layout.view_update_notice, root, false)
        banner.findViewById<TextView>(R.id.update_notice_title).text =
            activity.getString(R.string.update_available_title, release.version.toString())

        val close = {
            nag.dismiss(release)
            root.removeView(banner)
        }

        banner.findViewById<View>(R.id.update_notice_get).setOnClickListener {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
            } catch (e: ActivityNotFoundException) {
                // No browser installed: the release URL is also in the notification-free app
                // description, so a missing handler only means this tap did nothing.
                Log.w(TAG, "No browser to open ${release.htmlUrl}", e)
            }
            close()
        }
        banner.findViewById<View>(R.id.update_notice_dismiss).setOnClickListener { close() }

        root.addView(
            banner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )
    }

    private const val TAG = "HermesUpdate"
}

/**
 * The one preference file the update notice writes. It holds the dismissed release tag and
 * nothing else, in the app's private storage.
 */
object UpdatePrefs {

    const val FILE_NAME = "hermes_updates"
    const val KEY_DISMISSED_TAG = "dismissed_release_tag"

    fun state(context: Context): UpdateStateStore =
        PrefsUpdateState(context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE))

    private class PrefsUpdateState(private val prefs: SharedPreferences) : UpdateStateStore {
        override fun dismissedTag(): String? = prefs.getString(KEY_DISMISSED_TAG, null)

        override fun dismiss(tag: String) {
            prefs.edit().putString(KEY_DISMISSED_TAG, tag).apply()
        }
    }
}

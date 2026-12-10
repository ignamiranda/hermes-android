package io.github.ignamiranda.hermesandroid.webview

/** What the hardware/gesture back should do on this screen. */
enum class BackAction {
    /** The WebView has history left: go back through it. */
    NAVIGATE_BACK,

    /** The WebView is at its first page: leave the app, the way Android 10 expects. */
    FINISH_ACTIVITY,
}

/**
 * Back is the standard Android 10 behaviour: walk the WebView's history, and only when there is
 * none, finish the activity — one press, no "press again to exit" toast.
 *
 * Pure so the JVM suite can pin both branches without an activity.
 */
object BackPolicy {

    fun actionFor(canGoBack: Boolean): BackAction =
        if (canGoBack) BackAction.NAVIGATE_BACK else BackAction.FINISH_ACTIVITY
}

package io.github.ignamiranda.hermesandroid.shell

import android.content.res.AssetManager
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * The upstream bundle staged into `app/src/main/assets/webapp` by the `stageWebapp` Gradle task.
 *
 * Assets preserve the bundle's directory layout, so a bundle-relative path is just the asset
 * path under [root]. `AssetManager` throws for missing files; the bundle contract wants `null`.
 */
class AssetWebappBundle(
    private val assets: AssetManager,
    private val root: String = "webapp",
) : WebappBundle {

    override fun open(path: String): InputStream? {
        val safe = path.trim('/')
        if (safe.isEmpty()) return null
        return try {
            assets.open("$root/$safe", AssetManager.ACCESS_STREAMING)
        } catch (_: FileNotFoundException) {
            null
        } catch (_: IOException) {
            null
        }
    }
}

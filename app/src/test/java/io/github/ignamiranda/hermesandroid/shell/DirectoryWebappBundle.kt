package io.github.ignamiranda.hermesandroid.shell

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** Test-only bundle backed by a fixture directory (the JVM never sees Android's AssetManager). */
class DirectoryWebappBundle(private val root: Path) : WebappBundle {
    override fun open(path: String): InputStream? {
        val file = root.resolve(path).normalize()
        if (!file.startsWith(root) || !Files.isRegularFile(file)) return null
        return Files.newInputStream(file)
    }
}

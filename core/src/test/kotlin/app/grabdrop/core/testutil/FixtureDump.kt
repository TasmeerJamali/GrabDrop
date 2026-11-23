package app.grabdrop.core.testutil

import app.grabdrop.core.files.FileNames
import app.grabdrop.core.json.Json
import app.grabdrop.core.util.Sha256
import java.io.File

/**
 * Writes every fixture to disk for device tests: `<dir>/<nn>/<name>` plus `manifest.json` with the
 * name, type and SHA-256 the receiving phone must end up with. A fixture whose name cannot exist on
 * disk (the path-traversal one) is written under its sanitised name.
 */
fun main(args: Array<String>) {
    val dir = File(args.getOrElse(0) { "build/fixtures" })
    dir.deleteRecursively()
    dir.mkdirs()
    val manifest = ArrayList<Map<String, Any?>>()
    for ((i, f) in Fixtures.all.withIndex()) {
        val folder = File(dir, "%03d".format(i)).apply { mkdirs() }
        val diskName = if (f.name.contains('/') || f.name.contains('\\')) FileNames.sanitize(f.name) else f.name
        File(folder, diskName).writeBytes(f.bytes)
        manifest.add(
            mapOf(
                "dir" to folder.name, "file" to diskName, "sentName" to diskName, "expectedName" to f.expectedName,
                "mime" to f.expectedMime, "kind" to f.expectedKind.wire, "size" to f.bytes.size, "sha256" to Sha256.hex(f.bytes),
            ),
        )
    }
    File(dir, "manifest.json").writeText(Json.stringify(manifest), Charsets.UTF_8)
    println("wrote ${manifest.size} fixtures to ${dir.absolutePath}")
}

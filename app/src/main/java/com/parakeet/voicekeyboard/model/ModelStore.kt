package com.parakeet.voicekeyboard.model

import java.io.File
import java.io.IOException
import java.util.Properties

/**
 * Where models live on disk and whether they are fully installed. No Android dependencies.
 *
 * Layout under [root] (the app's files directory):
 *   models/<folderName>/            finished model (same place as in earlier versions)
 *   models/.staging-<id>/           being unpacked, never visible as a model
 *   downloads/<id>.tar.bz2.part     partial download (resumable)
 */
class ModelStore(
    root: File,
    private val freeBytesProvider: () -> Long = { root.usableSpace },
) {
    val modelsDir = File(root, "models")
    private val downloadsDir = File(root, "downloads")

    init {
        modelsDir.mkdirs()
        downloadsDir.mkdirs()
    }

    fun modelDir(spec: ParakeetModelSpec): File = File(modelsDir, spec.folderName)

    fun stagingDir(spec: ParakeetModelSpec): File = File(modelsDir, ".staging-${spec.id}")

    fun importStagingDir(): File = File(modelsDir, ".staging-import")

    fun partFile(spec: ParakeetModelSpec): File = File(downloadsDir, "${spec.id}.tar.bz2.part")

    private fun partMeta(spec: ParakeetModelSpec): File = File(partFile(spec).path + ".meta")

    private fun discardFile(spec: ParakeetModelSpec): File = File(downloadsDir, "${spec.id}.discard")

    fun freeBytes(): Long = freeBytesProvider()

    /** Throws [InsufficientSpaceException] unless [needBytes] (plus a safety margin) is free. */
    fun requireSpace(needBytes: Long) {
        val need = needBytes + needBytes / 20 + SPACE_MARGIN_BYTES
        val free = freeBytes()
        if (free < need) throw InsufficientSpaceException(need, free)
    }

    // ---- installed state -------------------------------------------------------------------

    /**
     * A model is installed when every required file exists and is complete. Models written by this
     * version carry a marker with exact sizes; folders left by older versions (no marker) are
     * accepted if the files are plausibly complete.
     */
    fun isInstalled(spec: ParakeetModelSpec): Boolean {
        val dir = modelDir(spec)
        if (!dir.isDirectory) return false
        val marker = readMarker(dir)
        for (f in spec.files) {
            val file = File(dir, f.name)
            if (!file.isFile) return false
            val len = file.length()
            if (len <= 0L) return false
            val recorded = marker?.get(f.name)
            if (recorded != null) {
                if (len != recorded) return false
            } else if (len < f.minBytes) {
                return false
            }
        }
        return true
    }

    /** Bytes the model's required files occupy on disk (0 if not installed). */
    fun installedBytes(spec: ParakeetModelSpec): Long {
        val dir = modelDir(spec)
        if (!dir.isDirectory) return 0L
        return spec.files.sumOf { File(dir, it.name).let { f -> if (f.isFile) f.length() else 0L } }
    }

    fun partialBytes(spec: ParakeetModelSpec): Long {
        val part = partFile(spec)
        return if (part.isFile) part.length() else 0L
    }

    /** Removes the installed model and every leftover of it (partial download, staging). */
    fun deleteAll(spec: ParakeetModelSpec) {
        modelDir(spec).deleteRecursively()
        clearTemporary(spec)
    }

    /** Removes the partial download and staging folder of [spec], but not the finished model. */
    fun clearTemporary(spec: ParakeetModelSpec) {
        partFile(spec).delete()
        partMeta(spec).delete()
        stagingDir(spec).deleteRecursively()
        File(modelsDir, ".old-${spec.id}").deleteRecursively()
    }

    // ---- cancel-with-discard handshake (Activity -> Worker) ---------------------------------

    fun requestDiscard(spec: ParakeetModelSpec) {
        try {
            discardFile(spec).writeText("1")
        } catch (_: IOException) {
        }
    }

    fun clearDiscardRequest(spec: ParakeetModelSpec) {
        discardFile(spec).delete()
    }

    fun isDiscardRequested(spec: ParakeetModelSpec): Boolean = discardFile(spec).isFile

    // ---- marker + atomic commit -------------------------------------------------------------

    fun writeMarker(dir: File, spec: ParakeetModelSpec, files: Map<String, Long>) {
        val p = Properties()
        p.setProperty("id", spec.id)
        for ((name, size) in files) p.setProperty("size.$name", size.toString())
        File(dir, MARKER_NAME).outputStream().use { p.store(it, "VoxKey model install") }
    }

    private fun readMarker(dir: File): Map<String, Long>? {
        val f = File(dir, MARKER_NAME)
        if (!f.isFile) return null
        return try {
            val p = Properties()
            f.inputStream().use { p.load(it) }
            val out = HashMap<String, Long>()
            for (name in p.stringPropertyNames()) {
                if (name.startsWith("size.")) {
                    val size = p.getProperty(name)?.toLongOrNull() ?: continue
                    out[name.removePrefix("size.")] = size
                }
            }
            if (out.isEmpty()) null else out
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Moves a fully unpacked [staging] folder into place as the model folder of [spec]. The
     * previous version (if any) is only removed after the new one is in place, so a failure can
     * never leave the user with a half-installed model.
     */
    fun commitStaging(staging: File, spec: ParakeetModelSpec) {
        val target = modelDir(spec)
        val old = File(modelsDir, ".old-${spec.id}")
        old.deleteRecursively()
        var movedOld = false
        if (target.exists()) {
            if (target.renameTo(old)) {
                movedOld = true
            } else {
                target.deleteRecursively()
            }
        }
        if (!staging.renameTo(target)) {
            if (movedOld) old.renameTo(target)
            throw IOException("Could not move the model into place")
        }
        old.deleteRecursively()
    }

    companion object {
        const val MARKER_NAME = ".install.properties"
        private const val SPACE_MARGIN_BYTES = 32L * 1024 * 1024
    }
}

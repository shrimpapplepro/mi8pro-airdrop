package com.th0rgal.razrairdrop

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Owly sends files, and can't read what other apps hand us, so that is copied for the time of a transfer. */
object ShareFiles {
    const val TEXT_NAME = "shared-note.txt"
    private const val PREFIX = "share-"
    private const val STALE_MS = 3_600_000L

    fun newDir(context: Context): File = Files.createTempDirectory(context.cacheDir.toPath(), PREFIX).toFile()

    /** Deleting a big file that was only just written takes seconds. */
    fun delete(dir: File) {
        CoroutineScope(Dispatchers.IO).launch { dir.deleteRecursively() }
    }

    /** A send that was killed leaves its files behind. */
    fun deleteStale(context: Context) {
        CoroutineScope(Dispatchers.IO).launch {
            val before = System.currentTimeMillis() - STALE_MS
            context.cacheDir.listFiles().orEmpty()
                .filter { it.name.startsWith(PREFIX) || it.name.startsWith("airdrop-stage-") }
                .filter { it.lastModified() < before }
                .forEach { it.deleteRecursively() }
        }
    }

    suspend fun write(text: String, dir: File): List<String> = withContext(Dispatchers.IO) {
        listOf(File(dir, TEXT_NAME).apply { writeText(text) }.path)
    }

    /** Copies each of [uris] into [dir] under its name in [names], numbered if there are two of it. */
    suspend fun copy(context: Context, uris: List<Uri>, names: List<String>, dir: File): List<String> =
        withContext(Dispatchers.IO) {
            uris.mapIndexed { i, uri ->
                ensureActive()
                val file = unused(dir, names.getOrNull(i).orEmpty().replace(Regex("[/\\\\\u0000]"), "_").ifBlank { "file" })
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("${file.name} can't be read")
                input.use { from -> file.outputStream().use { from.copyTo(it, 1 shl 20) } }
                file.path
            }
        }

    private fun unused(dir: File, name: String): File {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return generateSequence(1) { it + 1 }
            .map { n -> File(dir, if (n == 1) name else "${name.take(dot)}_$n${name.drop(dot)}") }
            .first { !it.exists() }
    }
}

package uk.co.armedpineapple.innoextract.service

import android.content.ContentResolver
import android.util.Log
import androidx.annotation.Keep
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import java.io.IOException

@Keep
class TemporaryExtractedFile @JvmOverloads constructor(
    temporaryDirectory: File,
    private val outputPath: String,
    private val contentResolver: ContentResolver,
    private val cache: DocumentFileCache,
    private val checkpoint: () -> Unit = {}
) : OutputFile, AutoCloseable {

    private val file: File = File.createTempFile("tmp", null, temporaryDirectory)

    @Keep
    override val path: String = file.absolutePath

    @Keep
    override val pathUtf8: ByteArray = path.toByteArray(Charsets.UTF_8)

    override fun close() {
        try {
            copyToOutputFile()
        } finally {
            try {
                file.delete()
            } catch (e: Exception) {
                // Don't allow this to throw
                Log.e(LOG_TAG, "Unable to delete temporary file.", e)
            }
        }
    }

    internal fun discard() {
        file.delete()
    }

    private fun copyToOutputFile() {
        Log.d(LOG_TAG, "Writing to target: $path")
        checkpoint()
        val outputFile = createDocumentFile()
        try {
            val stream = contentResolver.openOutputStream(outputFile.uri)
                ?: throw IOException("Couldn't open output file for writing.")
            stream.use { output ->
                FileInputStream(file).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkpoint()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { outputFile.delete() }
            throw e
        }
    }

    private fun createDocumentFile(): DocumentFile {
        val pathComponents = outputPath.split("/").filterNot { it.isEmpty() }
        val directoryPath = pathComponents.dropLast(1).joinToString("/")
        val documentRoot = cache.getDirectory(directoryPath)

        return documentRoot.createFile("*/*", pathComponents.last())
            ?: throw IOException("Could not create file.")
    }

    companion object {
        private const val LOG_TAG = "TemporaryExtractedFile"
    }
}
package uk.co.armedpineapple.innoextract.service

import androidx.annotation.Keep
import java.io.File


@Keep
class DirectAccessFile(outputPath: String) : OutputFile {
    @Keep
    override val path: String = File(outputPath).absolutePath

    @Keep
    override val pathUtf8: ByteArray = path.toByteArray(Charsets.UTF_8)

    init {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.createNewFile()
    }

    override fun close() {
    }
}
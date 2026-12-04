package uk.co.armedpineapple.innoextract.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Handler
import android.provider.OpenableColumns
import android.os.IBinder
import androidx.annotation.Keep
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.nio.charset.Charset


class ExtractService : Service(), IExtractService {

    private lateinit var temporaryRoot: File
    private var documentCache: DocumentFileCache? = null
    @Volatile private var isBusy = false
    @Volatile private var timedOut = false
    @Volatile private var callback: ExtractCallback? = null
    private val mainHandler by lazy { Handler(mainLooper) }
    private var configuration: Configuration? = null
    private var currentFile: String? = null
    private lateinit var notificationManager: NotificationManager
    private lateinit var notificationBuilder: NotificationCompat.Builder
    private val serviceBinder = ServiceBinder()

    override val isExtracting get() = isBusy

    private external fun nativeExtract(
        sourceFd: Int, filename: String, extractDir: String,
        sliceNames: Array<String>, sliceFds: IntArray
    ): Int

    private external fun nativeCheck(sourceFd: Int): InnoValidationResult

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onCreate() {
        super.onCreate()
        temporaryRoot = File(noBackupFilesDir, "extract")
        temporaryRoot.mkdirs()
        notificationManager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL, getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notification_channel_description) }
        notificationManager.createNotificationChannel(channel)
    }

    @Synchronized
    override fun check(toCheck: Uri): InnoValidationResult {
        if (isBusy) throw ServiceBusyException()
        return openInput(toCheck).use { nativeCheck(it.fd) }
    }

    @Synchronized
    override fun extract(
        toExtract: Uri, extractDir: File, callback: ExtractCallback, configuration: Configuration
    ) {
        if (isBusy) throw ServiceBusyException()
        documentCache = null
        doExtract(toExtract, emptyList(), extractDir.absolutePath, callback, configuration)
    }

    override fun extract(
        toExtract: Uri, extractDir: Uri, callback: ExtractCallback, configuration: Configuration
    ) = extract(toExtract, emptyList(), extractDir, callback, configuration)

    @Synchronized
    fun extract(
        toExtract: Uri, parts: List<Uri>, extractDir: Uri,
        callback: ExtractCallback, configuration: Configuration
    ) {
        if (isBusy) throw ServiceBusyException()
        val root = DocumentFile.fromTreeUri(this, extractDir)
            ?: throw IOException("Could not access the destination directory")
        documentCache = DocumentFileCache(root)
        doExtract(toExtract, parts, "/", callback, configuration)
    }

    private fun openInput(uri: Uri): ParcelFileDescriptor =
        contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Could not open installer input")

    private fun inputName(uri: Uri): String {
        val name = contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
        return name?.takeIf { it.isNotBlank() && '/' !in it && '\\' !in it }
            ?: throw IOException("Could not determine installer filename")
    }

    private fun doExtract(
        installer: Uri, parts: List<Uri>, output: String,
        callback: ExtractCallback, configuration: Configuration
    ) {
        timedOut = false
        if (configuration.showOngoingNotification) {
            notificationBuilder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
                .setSmallIcon(R.drawable.ic_extracting)
                .setContentTitle(getString(R.string.progress_notification_title))
                .setContentText(getString(R.string.progress_notification_text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
            try {
                startService(Intent(this, ExtractService::class.java))
                startForeground(ONGOING_NOTIFICATION, notificationBuilder.build())
            } catch (e: RuntimeException) {
                stopSelf()
                throw e
            }
        }

        this.callback = callback
        this.configuration = configuration
        currentFile = null
        lastNotificationProgress = -1
        isBusy = true

        Thread({
            val descriptors = mutableListOf<ParcelFileDescriptor>()
            val failure = try {
                val filename = inputName(installer)
                val names = parts.map(::inputName)
                val source = openInput(installer).also { descriptors.add(it) }
                val fds = parts.map { openInput(it).also(descriptors::add).fd }.toIntArray()
                val result = nativeExtract(source.fd, filename, output, names.toTypedArray(), fds)
                if (result != 0 || timedOut) IOException("Extraction failed (status $result)") else null
            } catch (e: Exception) {
                e
            } finally {
                descriptors.forEach { runCatching { it.close() } }
            }

            mainHandler.post {
                val resultCallback = this.callback ?: callback
                documentCache?.clearCache()
                documentCache = null
                this.callback = null
                this.configuration = null
                if (configuration.showOngoingNotification) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                isBusy = false

                if (configuration.showFinalNotification && !timedOut &&
                    (Build.VERSION.SDK_INT < 33 ||
                     checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED)
                ) {
                    val title = if (failure == null) R.string.final_notification_success_title
                        else R.string.extract_failed
                    notificationManager.notify(
                        FINAL_NOTIFICATION,
                        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
                            .setSmallIcon(R.drawable.ic_extracting)
                            .setContentTitle(getString(title))
                            .build()
                    )
                }
                if (failure == null) resultCallback.onSuccess() else resultCallback.onFailure(failure)
            }
        }, "InnoExtract").start()
    }

    fun reconnect(callback: ExtractCallback) {
        if (isBusy) this.callback = callback
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onBind(intent: Intent): IBinder = serviceBinder

    inner class ServiceBinder : Binder() {
        val service: ExtractService get() = this@ExtractService
    }

    private class ServiceBusyException : IllegalStateException()

    @Keep
    fun updateProgress(progress: Long, total: Long) {
        check(!timedOut) { "Foreground extraction timed out" }
        val file = currentFile ?: return
        if (configuration?.showOngoingNotification == true) {
            val percent = if (total > 0) (progress.toDouble() / total * 100).toInt() else 0
            if (percent != lastNotificationProgress) {
                lastNotificationProgress = percent
                notificationBuilder.setProgress(100, percent, total <= 0).setContentText(file)
                notificationManager.notify(ONGOING_NOTIFICATION, notificationBuilder.build())
            }
        }
        callback?.onProgress(progress, total, file)
    }

    private var lastNotificationProgress = -1

    @Keep
    fun updateCurrentFile(fileName: String) {
        currentFile = fileName
    }

    @Keep
    fun newFile(path: ByteArray): OutputFile {
        check(!timedOut) { "Foreground extraction timed out" }
        val pathStr = String(path, Charset.forName("UTF-8"))
        val cache = documentCache
        return if (cache != null) {
            TemporaryExtractedFile(temporaryRoot, pathStr, contentResolver, cache)
        } else {
            DirectAccessFile(pathStr)
        }
    }

    @Keep
    fun discardOutputFile(file: OutputFile) {
        (file as? TemporaryExtractedFile)?.discard()
    }

    companion object {
        private const val ONGOING_NOTIFICATION = 1
        private const val FINAL_NOTIFICATION = 2
        private const val NOTIFICATION_CHANNEL = "Extract Progress"

        init {
            System.loadLibrary("innoextract")
        }

    }
}
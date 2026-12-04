package uk.co.armedpineapple.innoextract.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.text.format.Formatter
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
    private val controls = Object()
    private var paused = false
    private var cancelled = false
    private var verifying = true
    private var jobId = 0L
    private var currentBytes = 0L
    private var totalBytes = 0L
    private var sampleBytes = 0L
    private var sampleTime = 0L
    private var bytesPerSecond = 0L
    private var failureMessage: String? = null
    private var integrityMismatch = false

    class PreflightIntegrityException(message: String) : IOException(message)
    private var destination: Uri? = null
    private var outputPath: String = ""

    private val serviceBinder = ServiceBinder()

    override val isExtracting get() = isBusy

    private external fun nativeExtract(
        sourceFd: Int, filename: String, extractDir: String,
        sliceNames: Array<String>, sliceFds: IntArray, verify: Boolean
    ): Int

    private external fun nativeCheck(sourceFd: Int): InnoValidationResult

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(controls) {
            if (isBusy && intent?.getLongExtra(EXTRA_JOB, -1) == jobId) {
                when (intent.action) {
                    ACTION_PAUSE -> {
                        paused = true
                        bytesPerSecond = 0
                    }
                    ACTION_RESUME -> {
                        paused = false
                        sampleTime = SystemClock.elapsedRealtime()
                        sampleBytes = currentBytes
                        controls.notifyAll()
                    }
                    ACTION_CANCEL -> {
                        cancelled = true
                        paused = false
                        controls.notifyAll()
                    }
                }
                if (!timedOut) notificationManager.notify(ONGOING_NOTIFICATION, progressNotification())
            }
        }
        return START_NOT_STICKY
    }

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
        destination = null
        doExtract(toExtract, emptyList(), extractDir.absolutePath, callback, configuration)
    }

    override fun extract(
        toExtract: Uri, extractDir: Uri, callback: ExtractCallback, configuration: Configuration
    ) = extract(toExtract, emptyList(), extractDir, callback, configuration)

    @Synchronized
    fun extract(
        toExtract: Uri, parts: List<Uri>, extractDir: Uri,
        callback: ExtractCallback, configuration: Configuration, verifyInstaller: Boolean = true
    ) {
        if (isBusy) throw ServiceBusyException()
        val root = DocumentFile.fromTreeUri(this, extractDir)
            ?: throw IOException("Could not access the destination directory")
        destination = extractDir
        documentCache = DocumentFileCache(root)
        doExtract(toExtract, parts, "/", callback, configuration, verifyInstaller)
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
        callback: ExtractCallback, configuration: Configuration, verifyInstaller: Boolean = true
    ) {
        this.callback = callback
        this.configuration = configuration
        timedOut = false
        currentFile = null
        failureMessage = null
        integrityMismatch = false
        outputPath = output
        synchronized(controls) {
            paused = false
            cancelled = false
            verifying = verifyInstaller
            jobId = SystemClock.elapsedRealtime()
            resetProgress()
        }
        if (configuration.showOngoingNotification) {
            try {
                startService(Intent(this, ExtractService::class.java))
                startForeground(ONGOING_NOTIFICATION, progressNotification())
            } catch (e: RuntimeException) {
                this.callback = null
                this.configuration = null
                stopSelf()
                throw e
            }
        }
        isBusy = true

        Thread({
            val descriptors = mutableListOf<ParcelFileDescriptor>()
            val failure = try {
                val filename = inputName(installer)
                val names = parts.map(::inputName)
                val source = openInput(installer).also { descriptors.add(it) }
                val fds = parts.map { openInput(it).also(descriptors::add).fd }.toIntArray()
                val sliceNames = names.toTypedArray()
                checkpoint()
                if (verifyInstaller) {
                    val verification = nativeExtract(source.fd, filename, output, sliceNames, fds, true)
                    checkpoint()
                    if (verification != 0) {
                        val detail = failureMessage ?: getString(R.string.integrity_failed)
                        if (integrityMismatch) throw PreflightIntegrityException(detail)
                        throw IOException(detail)
                    }
                    failureMessage = null
                    synchronized(controls) {
                        verifying = false
                        resetProgress()
                        if (configuration.showOngoingNotification) {
                            notificationManager.notify(ONGOING_NOTIFICATION, progressNotification())
                        }
                    }
                }
                val result = nativeExtract(source.fd, filename, output, sliceNames, fds, false)
                checkpoint()
                if (result != 0) IOException(failureMessage ?: getString(R.string.extract_failed))
                else null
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

                if (configuration.showFinalNotification && !timedOut && !cancelled &&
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
        synchronized(controls) {
            timedOut = true
            controls.notifyAll()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onBind(intent: Intent): IBinder = serviceBinder

    inner class ServiceBinder : Binder() {
        val service: ExtractService get() = this@ExtractService
    }

    private class ServiceBusyException : IllegalStateException()

    private fun checkpoint() = synchronized(controls) {
        while (paused && !cancelled && !timedOut) controls.wait()
        if (cancelled) throw IOException(getString(R.string.extraction_cancelled))
        if (timedOut) throw IOException(getString(R.string.extraction_timed_out))
    }

    private fun resetProgress() {
        currentBytes = 0
        totalBytes = 0
        sampleBytes = 0
        sampleTime = SystemClock.elapsedRealtime()
        bytesPerSecond = 0
    }

    private fun progressNotification(): android.app.Notification {
        val phase = when {
            cancelled -> R.string.extraction_cancelling
            paused -> R.string.extraction_paused
            verifying -> R.string.checking_installer
            else -> R.string.progress_notification_title
        }
        val percent = if (totalBytes > 0) {
            (currentBytes.toDouble() / totalBytes * 100).toInt().coerceIn(0, 100)
        } else 0
        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(R.drawable.ic_extracting)
            .setContentTitle(getString(phase))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, totalBytes == 0L)
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent != null) {
            notification.setContentIntent(PendingIntent.getActivity(
                this, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            ))
        }
        if (bytesPerSecond > 0 && !paused && !cancelled) {
            val seconds = ((totalBytes - currentBytes).coerceAtLeast(0) / bytesPerSecond)
            val eta = android.text.format.DateUtils.formatElapsedTime(seconds)
            notification.setContentText(getString(
                R.string.extraction_rate, Formatter.formatShortFileSize(this, bytesPerSecond), eta
            ))
        }
        if (!cancelled) {
            val action = if (paused) ACTION_RESUME else ACTION_PAUSE
            val label = if (paused) R.string.extraction_resume else R.string.extraction_pause
            notification.addAction(0, getString(label), controlIntent(action))
            notification.addAction(0, getString(android.R.string.cancel), controlIntent(ACTION_CANCEL))
        }
        return notification.build()
    }

    private fun controlIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this, action.hashCode(), Intent(this, ExtractService::class.java)
                .setAction(action).setData(Uri.parse("innodroid://extraction/$jobId"))
                .putExtra(EXTRA_JOB, jobId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    @Keep
    fun updateProgress(progress: Long, total: Long) {
        checkpoint()
        synchronized(controls) {
            currentBytes = progress
            totalBytes = total
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - sampleTime
            if (elapsed >= 1000) {
                bytesPerSecond = ((progress - sampleBytes).coerceAtLeast(0) * 1000.0 / elapsed).toLong()
                sampleBytes = progress
                sampleTime = now
                if (configuration?.showOngoingNotification == true && !timedOut) {
                    notificationManager.notify(ONGOING_NOTIFICATION, progressNotification())
                }
            }
        }
        val label = if (verifying) getString(R.string.checking_installer) else currentFile.orEmpty()
        callback?.onProgress(progress, total, label)
    }

    @Keep
    fun reportExtractionError(message: ByteArray) {
        if (failureMessage == null) {
            val error = message.toString(Charsets.UTF_8)
            integrityMismatch = error.startsWith("Integrity test failed") ||
                error.startsWith("Installer size mismatch")
            failureMessage = if (error.contains("could not open slice")) {
                getString(R.string.missing_installer_parts, error)
            } else error
        }
    }

    @Keep
    fun checkExtractionSpace(total: Long, scratch: Long) {
        checkpoint()
        val target = destination
        val volumeId = if (target?.authority == "com.android.externalstorage.documents") {
            DocumentsContract.getTreeDocumentId(target).substringBefore(':')
        } else null
        val primary = volumeId.equals("primary", ignoreCase = true)
        val volume = if (volumeId != null && !primary && Build.VERSION.SDK_INT >= 30) {
            getSystemService(StorageManager::class.java).storageVolumes
                .firstOrNull { it.uuid.equals(volumeId, ignoreCase = true) }?.directory
        } else null

        // Primary emulated storage and the app's temporary directory share internal storage.
        val insufficient = when {
            target == null -> {
                val parent = generateSequence(File(outputPath)) { it.parentFile }.firstOrNull { it.exists() }
                parent != null && StatFs(parent.path).availableBytes < total
            }
            primary && Environment.isExternalStorageEmulated() -> {
                val free = StatFs(temporaryRoot.path).availableBytes
                scratch > free || total > free - scratch
            }
            else -> StatFs(temporaryRoot.path).availableBytes < scratch ||
                (volume != null && StatFs(volume.path).availableBytes < total)
        }
        if (insufficient) {
            val size = Formatter.formatFileSize(this, total)
            val message = getString(R.string.insufficient_storage, size)
            failureMessage = message
            throw IOException(message)
        }
    }

    @Keep
    fun updateCurrentFile(fileName: String) {
        currentFile = fileName
    }

    @Keep
    fun newFile(path: ByteArray): OutputFile {
        checkpoint()
        val pathStr = String(path, Charset.forName("UTF-8"))
        val cache = documentCache
        return if (cache != null) {
            TemporaryExtractedFile(temporaryRoot, pathStr, contentResolver, cache, ::checkpoint)
        } else {
            DirectAccessFile(pathStr)
        }
    }

    @Keep
    fun discardOutputFile(file: OutputFile) {
        (file as? TemporaryExtractedFile)?.discard()
    }

    companion object {
        private const val ACTION_PAUSE = "innodroid.extraction.PAUSE"
        private const val ACTION_RESUME = "innodroid.extraction.RESUME"
        private const val ACTION_CANCEL = "innodroid.extraction.CANCEL"
        private const val EXTRA_JOB = "extraction_job"
        private const val ONGOING_NOTIFICATION = 1
        private const val FINAL_NOTIFICATION = 2
        private const val NOTIFICATION_CHANNEL = "Extract Progress"

        init {
            System.loadLibrary("innoextract")
        }

    }
}
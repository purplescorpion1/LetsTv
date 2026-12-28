package com.letstv.app.data.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.letstv.app.R
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.di.AppModule
import com.letstv.app.ui.MainActivity
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that runs every active recording without a player, surface, or visible UI.
 *
 * While at least one recording is running it holds a partial wake lock (CPU stays on with the
 * screen off) and a low-latency Wi-Fi lock, and shows an ongoing notification with a Stop action.
 * When nothing is recording it releases both locks and stops itself; scheduled recordings are
 * woken again by [RecordingAlarms], so idle time costs no battery. Each due task gets its own
 * coroutine and [ChannelRecorder], so several channels can record at once while the player plays
 * something else.
 */
class RecordingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private var supervisor: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastNotificationSignature: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        AppModule.recordings.initialize()
        when (intent?.action) {
            ACTION_STOP_ALL -> AppModule.recordings.stopActiveRecordings()
            ACTION_CANCEL -> intent.getStringExtra(EXTRA_TASK_ID)?.let { taskId ->
                jobs[taskId]?.cancel()
            }
        }
        ensureSupervisor()
        return START_STICKY
    }

    override fun onDestroy() {
        supervisor?.cancel()
        scope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    private fun ensureSupervisor() {
        if (supervisor?.isActive == true) return
        supervisor = scope.launch {
            while (isActive) {
                val now = System.currentTimeMillis()
                val tasks = AppModule.recordings.snapshot()
                for ((id, job) in jobs) {
                    val task = tasks.firstOrNull { it.id == id }
                    if (task == null || task.status == RecordingStatus.CANCELLED) {
                        job.cancel()
                    }
                }
                for (task in tasks) {
                    if (jobs.containsKey(task.id)) continue
                    when {
                        task.status == RecordingStatus.SCHEDULED && task.stopAt <= now -> {
                            AppModule.recordings.markMissed(task.id, "The recording window passed before it could start.")
                        }
                        task.status == RecordingStatus.RECORDING && task.stopAt <= now -> {
                            AppModule.recordings.markCompleted(
                                id = task.id,
                                bytes = task.bytesWritten,
                                fileName = task.fileName,
                                uri = task.fileUri,
                                completedAt = now,
                            )
                            // Unwind the recorder promptly (its own loop also notices stopAt); the
                            // output file stays in place.
                            jobs[task.id]?.cancel()
                        }
                        (task.status == RecordingStatus.SCHEDULED && task.startAt <= now) ||
                            task.status == RecordingStatus.RECORDING -> startJob(task)
                    }
                }
                if (jobs.isNotEmpty()) {
                    acquireLocks()
                    refreshNotification()
                } else {
                    releaseLocks()
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                    break
                }
                delay(500L)
            }
        }
    }

    private fun startJob(task: RecordingTask) {
        if (jobs.containsKey(task.id)) return
        val job = scope.launch(start = CoroutineStart.LAZY) { runRecording(task) }
        jobs[task.id] = job
        job.invokeOnCompletion { jobs.remove(task.id) }
        job.start()
    }

    private suspend fun runRecording(task: RecordingTask) {
        val taskId = task.id
        var output: RecordingOutput? = null
        var resumeBytes = 0L
        try {
            val current = AppModule.recordings.task(taskId) ?: return
            if (current.status == RecordingStatus.CANCELLED) return
            val resuming = current.status == RecordingStatus.RECORDING && !current.fileUri.isNullOrBlank()
            resumeBytes = if (resuming) current.bytesWritten else 0L
            if (current.status == RecordingStatus.SCHEDULED) AppModule.recordings.markRecording(taskId)
            val channel = AppModule.playlists.prepareChannel(current.playlistId, current.channel)
            val baseName = RecordingStorage.baseName(channel.name, current.programTitle, System.currentTimeMillis())
            val preferences = AppModule.recordingPreferences
            val service = this@RecordingService
            var opened = false
            val recorder = ChannelRecorder(
                client = AppModule.httpClient(),
                channel = channel,
                openOutput = { extension ->
                    val latest = AppModule.recordings.task(taskId)
                    val appendUri = latest?.fileUri?.takeIf { latest.status == RecordingStatus.RECORDING || resuming }
                    val created = if (!opened && appendUri != null) {
                        RecordingStorage.open(
                            context = service,
                            preferences = preferences,
                            baseName = baseName,
                            extension = extension,
                            appendUri = appendUri,
                            appendName = latest.fileName,
                        )
                    } else {
                        RecordingStorage.open(service, preferences, baseName, extension)
                    }
                    opened = true
                    output = created
                    if (!created.isAppend) AppModule.recordings.setOutput(taskId, created.fileName, created.uri)
                    created
                },
                initialBytes = resumeBytes,
            )
            val bytes = recorder.record(
                shouldStop = {
                    val latest = AppModule.recordings.task(taskId)
                    latest == null || latest.status == RecordingStatus.CANCELLED ||
                        System.currentTimeMillis() >= latest.stopAt
                },
                onProgress = { written -> AppModule.recordings.updateProgress(taskId, written) },
            )
            val latest = AppModule.recordings.task(taskId)
            if (latest?.status == RecordingStatus.CANCELLED) {
                output?.close()
                RecordingStorage.delete(this@RecordingService, output?.uri ?: latest.fileUri)
                AppModule.recordings.markCancelled(taskId)
            } else {
                output?.close()
                AppModule.recordings.markCompleted(
                    id = taskId,
                    bytes = maxOf(latest?.bytesWritten ?: 0L, bytes),
                    fileName = output?.fileName ?: latest?.fileName,
                    uri = output?.uri ?: latest?.fileUri,
                    completedAt = System.currentTimeMillis(),
                )
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                val latest = AppModule.recordings.task(taskId)
                output?.close()
                if (latest?.status == RecordingStatus.CANCELLED) {
                    RecordingStorage.delete(this@RecordingService, output?.uri ?: latest.fileUri)
                    AppModule.recordings.markCancelled(taskId)
                } else if (latest != null && latest.status == RecordingStatus.RECORDING) {
                    AppModule.recordings.markCompleted(
                        id = taskId,
                        bytes = maxOf(latest.bytesWritten, resumeBytes + (output?.bytesWritten ?: 0L)),
                        fileName = output?.fileName ?: latest.fileName,
                        uri = output?.uri ?: latest.fileUri,
                        completedAt = System.currentTimeMillis(),
                    )
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                output?.close()
                val latest = AppModule.recordings.task(taskId)
                if (latest?.status == RecordingStatus.CANCELLED) {
                    RecordingStorage.delete(this@RecordingService, output?.uri ?: latest.fileUri)
                    AppModule.recordings.markCancelled(taskId)
                } else {
                    AppModule.recordings.markFailed(
                        id = taskId,
                        message = failure.message ?: "Recording failed.",
                        bytes = maxOf(latest?.bytesWritten ?: 0L, resumeBytes + (output?.bytesWritten ?: 0L)),
                    )
                }
            }
        } finally {
            output?.close()
        }
    }

    // ------------------------------------------------------------------ foreground + locks

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun refreshNotification() {
        val active = AppModule.recordings.snapshot().filter { it.status == RecordingStatus.RECORDING }
        val signature = active.joinToString("|") { "${it.id}:${it.channel.name}" }
        if (signature == lastNotificationSignature) return
        lastNotificationSignature = signature
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun buildNotification(): Notification {
        val active = AppModule.recordings.snapshot().filter { it.status == RecordingStatus.RECORDING }
        val title = when {
            active.isEmpty() -> "LetsTv recording"
            active.size == 1 -> "Recording ${active[0].channel.name}"
            else -> "Recording ${active.size} channels"
        }
        val text = if (active.isEmpty()) {
            "Preparing recorder…"
        } else {
            active.joinToString(" · ") { task ->
                val program = task.programTitle?.takeIf { it.isNotBlank() }
                if (program != null) "${task.channel.name}: $program" else task.channel.name
            }
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stat_record, "Stop", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(CHANNEL_ID, NOTIFICATION_CHANNEL, NotificationManager.IMPORTANCE_LOW)
            .apply {
                description = "Shows active LetsTv recordings"
                setShowBadge(false)
            }
        manager.createNotificationChannel(channel)
    }

    @Suppress("WakelockTimeout")
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LetsTv:recording")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock?.isHeld != true) {
            runCatching {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    ?: return@runCatching
                // WIFI_MODE_FULL_LOW_LATENCY is API 29+; older Android 8/9 devices use the
                // high-performance lock so a recording keeps running with the screen off.
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifi.createWifiLock(mode, "LetsTv:recording")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    companion object {
        private const val CHANNEL_ID = "letstv_recording"
        private const val NOTIFICATION_CHANNEL = "LetsTv recording"
        private const val NOTIFICATION_ID = 0x5245

        const val ACTION_SYNC = "com.letstv.app.recording.SYNC"
        const val ACTION_CANCEL = "com.letstv.app.recording.CANCEL"
        const val ACTION_STOP_ALL = "com.letstv.app.recording.STOP_ALL"
        const val EXTRA_TASK_ID = "taskId"

        /** Starts/wakes the foreground service; it reconciles and starts whatever is due. */
        fun sync(context: Context) {
            runCatching {
                context.startForegroundService(
                    Intent(context, RecordingService::class.java).setAction(ACTION_SYNC),
                )
            }
        }

        /** Asks the service to cancel one running recording's job. */
        fun cancel(context: Context, taskId: String) {
            runCatching {
                context.startForegroundService(
                    Intent(context, RecordingService::class.java)
                        .setAction(ACTION_CANCEL)
                        .putExtra(EXTRA_TASK_ID, taskId),
                )
            }
        }
    }
}

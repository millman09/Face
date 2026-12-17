package com.example.clarity

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Saves the clear copy that [ExportCenter] asks for, and keeps going when Clarity's
 * screen is closed or the phone is locked: it runs as a foreground service with a
 * notification showing progress and a button to stop.
 */
class ExportService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    private var timedOut = false

    /** The latest start request; stopping with it leaves newer ones alone. */
    private var lastStartId = 0
    private var shownPercent = -1
    private var shownAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_STOP) {
            ExportCenter.cancel()
            if (work?.isActive != true) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // Started with startForegroundService(), which needs startForeground() at once.
        val request = ExportCenter.takePending()
        try {
            ServiceCompat.startForeground(this, PROGRESS_ID, progressNotification(null), serviceType())
        } catch (e: RuntimeException) {
            Log.e(TAG, "Couldn't save in the background", e)
            request?.let { ExportCenter.finish(it, ExportState.Failed(e.message)) }
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        shownPercent = -1
        if (request != null) {
            launchExport(request)
        } else if (work?.isActive != true) {
            stopInForeground()
        }
        // If Android ends the app, the save can't be resumed half way.
        return START_NOT_STICKY
    }

    private fun launchExport(request: ExportRequest) {
        timedOut = false
        // Started once [work] is set, so the end of the save can tell whether it's
        // still the current one.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val me = coroutineContext.job
            val started = SystemClock.elapsedRealtime()
            var result: ExportState = ExportState.Idle
            val wakeLock = holdWakeLock()
            try {
                val saved = VideoExporter(this@ExportService).export(
                    request.source,
                    request.info,
                    request.settings,
                ) { percent ->
                    val elapsed = (SystemClock.elapsedRealtime() - started) / 1000.0
                    val running = ExportState.Running(percent, estimateSecondsLeft(elapsed, percent))
                    ExportCenter.progress(running)
                    showProgress(running)
                }
                result = ExportState.Done(saved)
            } catch (e: CancellationException) {
                // Stopped by the user, or by Android's limit on background work.
                if (timedOut) result = ExportState.TimedOut
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Export failed", e)
                result = ExportState.Failed(e.message)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                ExportCenter.finish(request, result)
                if (result !is ExportState.Idle && !ExportCenter.screenVisible) showResult(applicationContext, result)
                // A newer save may have taken over the service.
                if (work === me) stopInForeground()
            }
        }
        work = job
        ExportCenter.attach(job)
        job.start()
    }

    /**
     * Android 15 and later allow 6 hours of this kind of background work a day, reset
     * whenever the user opens the app, then call this. The service must stop at once.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        work?.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // Ends a save still running, which releases its wake lock.
        scope.cancel()
        super.onDestroy()
    }

    /** Leaves the foreground and stops, unless a newer start is on its way. */
    private fun stopInForeground() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    private fun serviceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            // Before Android 15 there was no media processing type; this is the closest.
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }

    /** Keeps the processor running with the screen off, so a locked phone keeps saving. */
    private fun holdWakeLock(): PowerManager.WakeLock =
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Clarity:save")
            .apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_LIMIT_MS)
            }

    private fun showProgress(state: ExportState.Running) {
        val now = SystemClock.elapsedRealtime()
        // Android drops notification updates that come too often.
        if (state.percent == shownPercent || now - shownAt < PROGRESS_UPDATE_MS) return
        shownPercent = state.percent
        shownAt = now
        post(this, PROGRESS_ID, progressNotification(state))
    }

    private fun progressNotification(state: ExportState.Running?): Notification {
        val percent = state?.percent ?: 0
        val text = state?.secondsLeft?.let { getString(R.string.notify_saving_left, percent, formatDuration(this, it.toDouble())) }
            ?: getString(R.string.notify_saving_percent, percent)
        val stop = PendingIntent.getService(
            this,
            0,
            Intent(this, ExportService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_SAVING)
            .setSmallIcon(R.drawable.ic_auto_fix)
            .setContentTitle(getString(R.string.notify_saving_title))
            .setContentText(text)
            .setProgress(100, percent, state == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openAppIntent(this))
            .addAction(0, getString(R.string.cancel), stop)
            .build()
    }

    companion object {
        /** The notification of a finished save, removed when the screen opens. */
        const val RESULT_ID = 2

        private const val TAG = "Clarity"
        private const val PROGRESS_ID = 1
        private const val ACTION_STOP = "com.example.clarity.action.STOP_SAVING"
        private const val CHANNEL_SAVING = "saving"
        private const val CHANNEL_RESULTS = "results"
        private const val PROGRESS_UPDATE_MS = 1_000L

        // A safety net in case the service is never stopped. Long AI saves stay under it.
        private const val WAKE_LOCK_LIMIT_MS = 24 * 60 * 60 * 1000L

        private fun createChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannels(
                listOf(
                    NotificationChannel(
                        CHANNEL_SAVING,
                        context.getString(R.string.channel_saving),
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                    NotificationChannel(
                        CHANNEL_RESULTS,
                        context.getString(R.string.channel_results),
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                ),
            )
        }

        /** Shows [notification] if the user allows notifications; saving works either way. */
        private fun post(context: Context, id: Int, notification: Notification) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            NotificationManagerCompat.from(context).notify(id, notification)
        }

        private fun showResult(context: Context, state: ExportState) {
            val title: String
            val text: String
            when (state) {
                is ExportState.Done -> {
                    title = context.getString(R.string.notify_saved_title)
                    text = context.getString(R.string.notify_saved_text, state.video.displayName, "Movies/${VideoExporter.ALBUM}")
                }
                is ExportState.Failed -> {
                    title = context.getString(R.string.notify_failed_title)
                    text = state.reason ?: context.getString(R.string.export_failed)
                }
                ExportState.TimedOut -> {
                    title = context.getString(R.string.notify_failed_title)
                    text = context.getString(R.string.export_timed_out)
                }
                else -> return
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_RESULTS)
                .setSmallIcon(R.drawable.ic_auto_fix)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(context))
                .build()
            post(context, RESULT_ID, notification)
        }

        /** Brings Clarity's screen back as it was, or opens it if it was closed. */
        private fun openAppIntent(context: Context): PendingIntent =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java)
                    .setAction(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}

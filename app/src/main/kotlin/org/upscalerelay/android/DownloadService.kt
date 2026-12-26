package org.upscalerelay.android

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps downloads going with the app closed or the screen off. The work is
 * the [Downloads] manager's; this gives it a process, a notification, and an
 * awake device while bytes come.
 *
 * Android lets a dataSync service run for six hours a day (since 15), counted
 * anew whenever the user opens the app. What is unfinished then waits for
 * that, as it does when the server stays away: the file goes on where it ends.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager by lazy { Downloads.manager(this) }
    private var work: Job? = null
    private var lastStart = 0
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock

    /** Looks at a waiting download now and then although the device sleeps. */
    private val lookAgain = AlarmManager.OnAlarmListener {
        wakeLock.acquire(LOOK_MILLIS)
        manager.lookAgain()
        setAlarm()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Progress of upscaled downloads" },
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "upscalerelay:downloads")
            .apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION") // As in PlaybackService: Samsung's standby Wi-Fi drops connections without it.
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "upscalerelay:downloads")
            .apply { setReferenceCounted(false) }
        scope.launch {
            manager.downloads.collect { list ->
                downloadNotice(list)?.let {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(it))
                }
                delay(NOTIFICATION_INTERVAL_MILLIS)
            }
        }
        scope.launch {
            manager.downloads.map { list -> list.any { it.isMoving } }.distinctUntilChanged().collectLatest { moving ->
                getSystemService(AlarmManager::class.java).cancel(lookAgain)
                wakeLock.acquire(AWAKE_LIMIT_MILLIS)
                wifiLock.acquire()
                if (!moving) {
                    // The next file usually starts within moments of the last.
                    delay(STAY_AWAKE_MILLIS)
                    letSleep()
                    setAlarm()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(
                NOTIFICATION_ID,
                notification(downloadNotice(manager.downloads.value) ?: DownloadNotice("Downloads", "", null)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (error: IllegalStateException) {
            // The six hours are used up. Opening the app grants new ones.
            AppLog.w(TAG, "downloads cannot run now: ${error.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).cancel(PAUSED_NOTIFICATION_ID)
        lastStart = startId
        if (work?.isActive != true) {
            work = scope.launch {
                do {
                    val start = lastStart
                    manager.run()
                    // Something may have been added as the last download ended.
                } while (start != lastStart)
                stopSelf(lastStart)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLog.i(TAG, "Android's time for downloads is used up")
        getSystemService(NotificationManager::class.java).notify(
            PAUSED_NOTIFICATION_ID,
            builder()
                .setContentTitle("Downloads paused")
                .setContentText("Android stops them after six hours. Open the app to go on.")
                .setAutoCancel(true)
                .build(),
        )
        // Within seconds, or Android ends the app.
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        // Its own goes with the service, except when it was refused its start.
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        getSystemService(AlarmManager::class.java).cancel(lookAgain)
        letSleep()
        super.onDestroy()
    }

    private fun letSleep() {
        if (wakeLock.isHeld) wakeLock.release()
        if (wifiLock.isHeld) wifiLock.release()
    }

    private fun setAlarm() {
        getSystemService(AlarmManager::class.java).setWindow(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + LOOK_AGAIN_MILLIS,
            LOOK_AGAIN_MILLIS,
            "$TAG:look",
            lookAgain,
            null,
        )
    }

    private fun builder(): Notification.Builder = Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                2,
                Intent(this, MainActivity::class.java).setAction(ACTION_SHOW_DOWNLOADS),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )

    private fun notification(notice: DownloadNotice): Notification = builder()
        .setContentTitle(notice.title)
        .setContentText(notice.text)
        .setProgress(PROGRESS_STEPS, ((notice.progress ?: 0.0) * PROGRESS_STEPS).toInt(), notice.progress == null)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_PROGRESS)
        .build()

    companion object {
        /** Opens the app on its downloads. */
        const val ACTION_SHOW_DOWNLOADS = "org.upscalerelay.android.action.SHOW_DOWNLOADS"

        private const val TAG = "RelayDownloads"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 42
        private const val PAUSED_NOTIFICATION_ID = 43
        private const val PROGRESS_STEPS = 1000
        private const val NOTIFICATION_INTERVAL_MILLIS = 1_000L

        /** More than the service may run: a bound for a lock nobody released. */
        private const val AWAKE_LIMIT_MILLIS = 7L * 60 * 60 * 1000

        /** Longer than the manager waits between two looks at the server. */
        private const val STAY_AWAKE_MILLIS = 2L * 60 * 1000
        private const val LOOK_AGAIN_MILLIS = 10L * 60 * 1000
        private const val LOOK_MILLIS = 30_000L

        /** Only with the app in sight: Android lets none start from the background. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, DownloadService::class.java))
            } catch (error: IllegalStateException) {
                AppLog.w(TAG, "downloads cannot start now: ${error.message}")
            }
        }
    }
}

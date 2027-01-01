package app.repouploader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Keeps the app running while an upload is in progress, and says how it ended. */
class UploadService : Service() {
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        active = this
        val task = (application as App).model.task
        // Android needs the notification first, even if the work has already finished.
        val note = build(this, "Uploading", stage((task as? Task.Running)?.step), ongoing = true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ONGOING, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ONGOING, note)
        if (task !is Task.Running) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else if (lock == null) {
            lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "repoupload:upload")
                .apply { acquire(40 * 60_000L) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (active === this) active = null
        lock?.let { if (it.isHeld) it.release() }
        lock = null
        super.onDestroy()
    }

    /** Android limits how long this kind of work may run. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    companion object {
        private const val ONGOING = 1
        private const val RESULT = 2
        private const val PROGRESS = "progress"
        private const val DONE = "done"
        private var active: UploadService? = null

        // Notifications show on the lock screen and outlive a sign-out, so they never carry file or repository names.
        private fun stage(step: Step?) = when (step) {
            Step.PULL_REQUEST -> "Opening the pull request"
            Step.CHECKS -> "Waiting for checks"
            Step.MERGE -> "Merging"
            null -> "Starting"
        }

        /** False when the user turned notifications off, so the screen does not promise one. */
        fun canNotify(c: Context): Boolean {
            val m = manager(c)
            return m.areNotificationsEnabled() && m.getNotificationChannel(DONE)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        private fun manager(c: Context) = c.getSystemService(NotificationManager::class.java).apply {
            createNotificationChannel(NotificationChannel(PROGRESS, "Upload in progress", NotificationManager.IMPORTANCE_LOW))
            createNotificationChannel(NotificationChannel(DONE, "Upload finished", NotificationManager.IMPORTANCE_DEFAULT))
        }

        private fun build(c: Context, title: String, text: String, ongoing: Boolean): Notification {
            manager(c)
            val open = PendingIntent.getActivity(
                c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Builder(c, if (ongoing) PROGRESS else DONE)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open).setOngoing(ongoing).setAutoCancel(!ongoing).setOnlyAlertOnce(true)
                .build()
        }

        private fun service(c: Context) {
            // Android can refuse a start from the background. The upload still runs, so this is not an error.
            try { c.startForegroundService(Intent(c, UploadService::class.java)) } catch (_: IllegalStateException) {}
        }

        /** How the runs after a merge went. Null means the watch was dropped. No file or repository names. */
        fun followed(c: Context, after: After?) {
            // The service stayed up for the watch; it ends with it.
            active?.let { it.stopForeground(STOP_FOREGROUND_REMOVE); it.stopSelf() }
            manager(c).cancel(ONGOING)
            if (after == null) return
            val text = when (after.state) {
                RunState.PASSED -> "The runs after the merge passed."
                RunState.FAILED -> "A run after the merge failed."
                RunState.CANCELLED -> "A run after the merge was cancelled."
                RunState.RUNNING -> "Runs after the merge are still going."
                RunState.NONE -> "No run seen after the merge."
                RunState.UNREAD -> "Couldn't read the runs after the merge."
            }
            manager(c).notify(RESULT, build(c, "Uploaded", text, ongoing = false))
        }

        /** Called on every change of the current task. */
        fun update(c: Context, before: Task, now: Task) {
            if (now is Task.Running) {
                if (before !is Task.Running) { manager(c).cancel(RESULT); service(c) }
                else manager(c).notify(ONGOING, build(c, "Uploading", stage(now.step), ongoing = true))
                return
            }
            // A new choice, a sign-out or an account switch clears the last result.
            if (now is Task.Idle) manager(c).cancel(RESULT)
            if (before !is Task.Running) return
            // A start still on its way sees that the work is over and stops itself.
            // After a merge the service stays up while the runs on the default branch are watched.
            if (now is Task.Done && (c.applicationContext as App).model.following)
                manager(c).notify(ONGOING, build(c, "Uploaded", "Checking what runs after the merge", ongoing = true))
            else {
                active?.let { it.stopForeground(STOP_FOREGROUND_REMOVE); it.stopSelf() }
                manager(c).cancel(ONGOING)
            }
            when (now) {
                is Task.Done -> {
                    // Checks can pass and the merge still be refused: that is not "Uploaded".
                    val model = (c.applicationContext as App).model
                    val merged = model.merged
                    manager(c).notify(RESULT, build(c, if (merged) "Uploaded" else "Not merged yet", if (merged) "Open RepoUpload to see it." else "Open RepoUpload to finish.", ongoing = false))
                }
                is Task.Failed -> manager(c).notify(RESULT, build(c, "Upload stopped", "Open RepoUpload to see why.", ongoing = false))
                else -> Unit
            }
        }
    }
}

package re.abbot.librecr.app.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import re.abbot.librecr.app.R
import re.abbot.librecr.app.data.GlucoseUnit
import re.abbot.librecr.app.log.BleLog
import re.abbot.librecr.app.wear.WearDataSync

/**
 * A glucose alarm rung on the wrist on the phone's behalf. The phone decides when (thresholds,
 * snooze, night hours) and sends it here. At night a non-urgent alarm starts with short, soft taps
 * that build up, and the phone rings itself only if nobody answers here within 10 minutes.
 *
 * Snooze/Stop on the watch go back to the phone. An answer on the phone, or the value returning
 * to range, dismisses the alarm here.
 */
object WatchGlucoseAlarm {
    const val ACTION_SNOOZE = "re.abbot.librecr.app.alarm.WATCH_SNOOZE"
    const val ACTION_STOP = "re.abbot.librecr.app.alarm.WATCH_STOP"
    const val EXTRA_TOKEN = "re.abbot.librecr.app.alarm.WATCH_TOKEN"
    private const val ANSWER_SNOOZE = "snooze"
    private const val ANSWER_STOP = "stop"
    private const val CHANNEL_ID = "librecr_watch_alarm"
    private const val NOTIF_ID = 91
    /**
     * Last resort when the phone's dismissal never arrives (link lost): the watch gives up its
     * part. Well past the phone's own 10-minute escalation, which keeps ringing until answered.
     */
    private const val MAX_RING_MS = 30 * 60_000L

    data class Ringing(
        val token: Long,
        val kind: String,
        val mgDl: Int,
        val unit: GlucoseUnit,
        val gentle: Boolean,
    )

    private val state = MutableStateFlow<Ringing?>(null)
    /** The alarm ringing on the watch right now; [WatchAlarmActivity] closes when it turns null. */
    val ringing: StateFlow<Ringing?> = state.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    // Main thread only.
    private var vibrator: Vibrator? = null
    private var ringCap: Runnable? = null

    /**
     * Called from the Data Layer listener while it is still handling the phone's message. That
     * matters: Wear OS has no full-screen intents, and the only moment the app may bring up its
     * screen from the background is while the Data Layer service binding is live (the same way
     * the official Wear samples open an activity on a phone message). So the screen is started
     * right here, synchronously, and the rest happens on the main thread.
     */
    fun ring(context: Context, payload: ByteArray) {
        val app = context.applicationContext
        val alarm = runCatching { parse(payload) }.getOrElse {
            BleLog.log("watch alarm: bad ring payload: ${it.message ?: it::class.java.simpleName}")
            return
        }
        // Publish first: the screen reads it as soon as it starts and closes if it finds nothing.
        state.value = alarm
        val screen = runCatching {
            context.startActivity(Intent(context, WatchAlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.exceptionOrNull()?.let { "failed: ${it.message ?: it::class.java.simpleName}" } ?: "requested"
        mainHandler.post {
            if (state.value?.token != alarm.token) return@post // replaced or answered meanwhile
            stopVibration()
            val rendering = runCatching {
                val motor = defaultVibrator(app)
                vibrator = motor
                if (motor == null) "no vibrator" else WatchAlarmHaptics.play(motor, alarm.gentle)
            }.getOrElse { "failed: ${it.message ?: it::class.java.simpleName}" }
            // The notification keeps Snooze/Stop reachable from the notification list if the
            // system refused to bring the screen up.
            postNotification(app, alarm)
            ringCap?.let(mainHandler::removeCallbacks)
            ringCap = Runnable {
                if (state.value?.token == alarm.token) end(app, "no dismissal from the phone after ${MAX_RING_MS / 60_000} min")
            }.also { mainHandler.postDelayed(it, MAX_RING_MS) }
            BleLog.log(
                "watch alarm: ring token=${alarm.token} kind=${alarm.kind} mgdl=${alarm.mgDl} " +
                    "gentle=${alarm.gentle} haptics=$rendering screen=$screen",
            )
        }
    }

    /** The phone answered the alarm, or the value is back in range. */
    fun dismiss(context: Context, payload: ByteArray) {
        val app = context.applicationContext
        val token = runCatching { JSONObject(String(payload)).optLong("token", 0L) }.getOrDefault(0L)
        mainHandler.post {
            val current = state.value ?: return@post
            if (token != 0L && token != current.token) return@post // an older alarm's dismissal
            end(app, "dismissed by the phone")
        }
    }

    /**
     * Snooze or Stop pressed on the watch screen or on the notification, for the alarm [token]
     * (0 = whichever is ringing). An answer meant for an alarm that has since been replaced is
     * dropped rather than applied to the new one.
     */
    fun answer(context: Context, snooze: Boolean, token: Long = 0L) {
        val app = context.applicationContext
        mainHandler.post {
            val current = state.value ?: return@post
            if (token != 0L && token != current.token) return@post
            val action = if (snooze) ANSWER_SNOOZE else ANSWER_STOP
            end(app, "answered on the watch: $action")
            WearDataSync.sendAlarmAnswer(app, current.token, action)
        }
    }

    fun titleRes(kind: String): Int = when (kind) {
        "URGENT_LOW" -> R.string.watch_alarm_title_urgent_low
        "LOW" -> R.string.watch_alarm_title_low
        "HIGH" -> R.string.watch_alarm_title_high
        "PERSISTENT_HIGH" -> R.string.watch_alarm_title_persistent_high
        "PERSISTENT_LOW" -> R.string.watch_alarm_title_persistent_low
        else -> R.string.watch_alarm_title
    }

    private fun end(app: Context, reason: String) {
        ringCap?.let(mainHandler::removeCallbacks)
        ringCap = null
        stopVibration()
        runCatching { notificationManager(app).cancel(NOTIF_ID) }
        state.value = null
        BleLog.log("watch alarm: ended ($reason)")
    }

    private fun stopVibration() {
        runCatching { vibrator?.cancel() }
        vibrator = null
    }

    private fun parse(payload: ByteArray): Ringing {
        val json = JSONObject(String(payload))
        return Ringing(
            token = json.getLong("token"),
            kind = json.optString("kind"),
            mgDl = json.getInt("mgDl"),
            unit = GlucoseUnit.fromName(json.optString("unit")),
            gentle = json.optBoolean("gentle", true),
        )
    }

    private fun postNotification(app: Context, alarm: Ringing) {
        val nm = notificationManager(app)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    app.getString(R.string.watch_alarm_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    // The app plays the vibration itself (the gentle taps); the channel must not
                    // add a buzz or a sound of its own.
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val screen = PendingIntent.getActivity(
            app,
            0,
            Intent(app, WatchAlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            flags,
        )
        val snooze = PendingIntent.getBroadcast(
            app,
            1,
            Intent(app, WatchAlarmActionReceiver::class.java).setAction(ACTION_SNOOZE).putExtra(EXTRA_TOKEN, alarm.token),
            flags,
        )
        val stop = PendingIntent.getBroadcast(
            app,
            2,
            Intent(app, WatchAlarmActionReceiver::class.java).setAction(ACTION_STOP).putExtra(EXTRA_TOKEN, alarm.token),
            flags,
        )
        // No full-screen intent: Wear OS doesn't support them; ring() starts the screen itself.
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(app.getString(titleRes(alarm.kind)))
            .setContentText(alarm.unit.formatWithUnit(alarm.mgDl))
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .setLocalOnly(true)
            .setContentIntent(screen)
            // Swiping it away counts as Snooze, so it can't leave the wrist buzzing unanswered.
            .setDeleteIntent(snooze)
            .addAction(action(app, android.R.drawable.ic_menu_recent_history, R.string.watch_alarm_snooze, snooze))
            .addAction(action(app, android.R.drawable.ic_menu_close_clear_cancel, R.string.watch_alarm_stop, stop))
            .build()
        runCatching { nm.notify(NOTIF_ID, notification) }
            .onFailure { BleLog.log("watch alarm: notify failed: ${it.message ?: it::class.java.simpleName}") }
    }

    private fun action(app: Context, icon: Int, label: Int, intent: PendingIntent): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(app, icon), app.getString(label), intent).build()

    private fun defaultVibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    private fun notificationManager(context: Context): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}

/** Snooze / Stop on the watch alarm notification (and swipe-away, as Snooze). */
class WatchAlarmActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val snooze = when (intent.action) {
            WatchGlucoseAlarm.ACTION_SNOOZE -> true
            WatchGlucoseAlarm.ACTION_STOP -> false
            else -> return
        }
        // Keep the process up briefly so the answer reaches the phone before it would ring.
        val pending = goAsync()
        WatchGlucoseAlarm.answer(context, snooze, intent.getLongExtra(WatchGlucoseAlarm.EXTRA_TOKEN, 0L))
        Handler(Looper.getMainLooper()).postDelayed({ pending.finish() }, ANSWER_GRACE_MS)
    }

    private companion object {
        const val ANSWER_GRACE_MS = 3_000L
    }
}

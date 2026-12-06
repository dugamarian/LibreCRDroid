package re.abbot.librecr.app.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import re.abbot.librecr.app.R
import re.abbot.librecr.app.data.AlarmSettings
import re.abbot.librecr.app.data.GlucoseUnit
import re.abbot.librecr.app.log.BleLog
import re.abbot.librecr.app.stats.GlucoseSample
import re.abbot.librecr.app.ui.standby.StandbyController
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns alarm firing + snooze state for the whole process. The foreground service funnels every
 * reading through [onReading]; [AlarmActivity] and [AlarmActionReceiver] call snooze/stop. A
 * high-importance channel with a full-screen intent is what surfaces the alarm over the lock
 * screen. Snooze re-alerts after N minutes if still breaching; Stop stays silent until the value
 * returns to range.
 *
 * The sound and vibration are one shared [AlarmFeedback], never the channel's own effects (Android
 * can mute those, see [AlarmFeedback]). The alarm notification starts it, an [AlarmActivity] shown
 * on top takes it over, and Snooze/Stop silence it whoever holds it.
 */
object GlucoseAlarmManager {
    const val CHANNEL_ID = "librecr_alarm"
    private const val NOTIF_ID = 42
    const val EXTRA_KIND = "re.abbot.librecr.app.alarm.KIND"
    const val EXTRA_MGDL = "re.abbot.librecr.app.alarm.MGDL"
    const val EXTRA_UNIT = "re.abbot.librecr.app.alarm.UNIT"
    const val EXTRA_SNOOZE_MIN = "re.abbot.librecr.app.alarm.SNOOZE_MIN"
    const val EXTRA_DIRECT_LAUNCH_TOKEN = "re.abbot.librecr.app.alarm.DIRECT_LAUNCH_TOKEN"
    const val ACTION_SNOOZE = "re.abbot.librecr.app.alarm.SNOOZE"
    const val ACTION_STOP = "re.abbot.librecr.app.alarm.STOP"

    private val snoozedUntil = ConcurrentHashMap<AlarmKind, Long>()
    private val launchTokens = AtomicLong()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var firing: AlarmKind? = null
    @Volatile private var pendingDirectLaunchToken = 0L
    /** Channel creation is idempotent; skip the per-reading binder round-trip after the first check. */
    @Volatile private var channelEnsured = false
    private val feedbackOwners = AtomicLong()
    // The shared alarm sound and who answers for it. Main thread only: every access is posted to
    // [mainHandler], so start/stop requests from any thread run in the order they were made.
    private var feedback: AlarmFeedback? = null
    private var feedbackOwner = NO_FEEDBACK_OWNER

    fun onReading(
        context: Context,
        mgDl: Int,
        config: AlarmSettings,
        recentSamples: List<GlucoseSample>,
        unit: GlucoseUnit = GlucoseUnit.MG_DL,
    ) {
        ensureChannel(context)
        val now = System.currentTimeMillis()
        val minute = minuteOfDay(now)
        val snoozed: (AlarmKind) -> Boolean = { (snoozedUntil[it] ?: 0L) > now }

        val immediateRaw = AlarmEvaluator.rawBreach(mgDl, config)
        val persistentRaw = AlarmEvaluator.persistentRawKind(recentSamples, now, config)
        BleLog.log(
            "alarm onReading mgdl=$mgDl enabled=${config.enabled} immRaw=$immediateRaw " +
                "persRaw=$persistentRaw firing=$firing samples=${recentSamples.size}",
        )

        if (immediateRaw == null && persistentRaw == null) {
            // Fully back to normal on every front: clear the episode and snoozes so a new breach re-alerts.
            if (firing != null) {
                cancel(context)
                // Ringing held by the notification ends with it; an open alarm screen keeps
                // ringing until it is answered, as it always has.
                releaseFeedback(NOTIFICATION_FEEDBACK_OWNER)
            }
            WatchAlarmRelay.dismiss(context, "back in range", includeTest = false)
            firing = null
            snoozedUntil.clear()
            return
        }
        if (!config.enabled) return

        // Acute (immediate) alarms take priority over persistent ones.
        val immediate = AlarmEvaluator.evaluate(mgDl, config, minute, snoozed)
        val persistent = if (immediate == null) {
            AlarmEvaluator.persistentDecision(recentSamples, now, minute, config, snoozed)
        } else {
            null
        }
        val decision = immediate ?: persistent ?: return
        if (firing != decision.kind) {
            firing = decision.kind
            val watch = watchMode(config, decision.kind, minute)
            BleLog.log("alarm FIRE kind=${decision.kind} mgdl=${decision.mgDl} watch=$watch")
            deliver(context, decision.kind, decision.mgDl, config.snoozeMinutes, unit, watch)
        }
    }

    fun snooze(context: Context, kind: AlarmKind, minutes: Int) {
        snoozedUntil[kind] = System.currentTimeMillis() + minutes * 60_000L
        firing = null
        pendingDirectLaunchToken = 0L
        cancel(context)
        stopFeedback("snooze")
        WatchAlarmRelay.dismiss(context, "snooze")
    }

    fun stop(context: Context, kind: AlarmKind) {
        firing = kind
        pendingDirectLaunchToken = 0L
        cancel(context)
        stopFeedback("stop")
        WatchAlarmRelay.dismiss(context, "stop")
    }

    /** How the watch takes part in an alarm (gentle night wake, see [WatchAlarmRelay]). */
    private enum class WatchMode {
        /** Phone only, as before. */
        OFF,
        /** Gentle vibration on the watch first; the phone rings only if nobody answers there. */
        GENTLE_FIRST,
        /** Urgent: the phone rings at once and the watch vibrates at full strength with it. */
        ALONGSIDE,
    }

    private fun watchMode(config: AlarmSettings, kind: AlarmKind, minute: Int): WatchMode = when {
        !config.watchGentleWakeEnabled -> WatchMode.OFF
        !AlarmEvaluator.inWindow(minute, config.watchGentleStartMinutes, config.watchGentleEndMinutes) -> WatchMode.OFF
        kind == AlarmKind.URGENT_LOW -> WatchMode.ALONGSIDE
        else -> WatchMode.GENTLE_FIRST
    }

    private fun deliver(
        context: Context,
        kind: AlarmKind,
        mgDl: Int,
        snoozeMinutes: Int,
        unit: GlucoseUnit,
        watch: WatchMode,
        test: Boolean = false,
    ) {
        val app = context.applicationContext
        when (watch) {
            WatchMode.OFF -> {
                // A watch alarm left from an earlier kind in this episode must not keep buzzing.
                WatchAlarmRelay.dismiss(app, "phone-only alarm")
                fire(app, kind, mgDl, snoozeMinutes, unit)
            }
            WatchMode.ALONGSIDE -> {
                WatchAlarmRelay.ring(app, kind, mgDl, unit, snoozeMinutes, gentle = false, test = test)
                fire(app, kind, mgDl, snoozeMinutes, unit)
            }
            WatchMode.GENTLE_FIRST ->
                WatchAlarmRelay.ring(app, kind, mgDl, unit, snoozeMinutes, gentle = true, test = test) {
                    BleLog.log("alarm FIRE on phone after the watch kind=$kind mgdl=$mgDl")
                    fire(app, kind, mgDl, snoozeMinutes, unit)
                }
        }
    }

    /** A fresh id for one [AlarmActivity] instance to hold the alarm sound under. */
    fun newFeedbackOwner(): Long = feedbackOwners.incrementAndGet()

    /**
     * Rings the alarm sound + vibration, or keeps the current ringing going without restarting it,
     * and makes [owner] the one that answers for it.
     */
    fun startFeedback(context: Context, owner: Long) {
        val app = context.applicationContext
        mainHandler.post {
            val player = feedback ?: AlarmFeedback(app).also { feedback = it }
            if (!player.active) {
                player.start()
                BleLog.log("alarm feedback started owner=$owner active=${player.active}")
            }
            feedbackOwner = owner
        }
    }

    /**
     * Silences the alarm only if [owner] still holds it: a newer alarm screen, or a notification
     * posted since, keeps ringing.
     */
    fun releaseFeedback(owner: Long) {
        mainHandler.post { if (feedbackOwner == owner) stopFeedbackNow("released by $owner") }
    }

    private fun stopFeedback(reason: String) {
        mainHandler.post { stopFeedbackNow(reason) }
    }

    private fun stopFeedbackNow(reason: String) {
        feedbackOwner = NO_FEEDBACK_OWNER
        val player = feedback?.takeIf { it.active } ?: return
        player.stop()
        BleLog.log("alarm feedback stopped ($reason)")
    }

    fun markDirectLaunchPresented(token: Long) {
        if (token != 0L && pendingDirectLaunchToken == token) {
            pendingDirectLaunchToken = 0L
            BleLog.log("alarm direct launch confirmed token=$token")
        }
    }

    /** Fire a sample LOW alarm so the user can preview the full-screen experience. */
    fun fireTest(context: Context, snoozeMinutes: Int, unit: GlucoseUnit = GlucoseUnit.MG_DL) {
        ensureChannel(context)
        firing = AlarmKind.LOW
        BleLog.log("alarm fireTest snooze=$snoozeMinutes")
        fire(context, AlarmKind.LOW, 55, snoozeMinutes, unit)
    }

    /**
     * Sample LOW alarm through the gentle night wake, whatever the hour: the watch vibrates first
     * and the phone rings after [WatchAlarmRelay.ESCALATE_AFTER_MS] if it is not answered there.
     */
    fun fireWatchTest(context: Context, snoozeMinutes: Int, unit: GlucoseUnit = GlucoseUnit.MG_DL) {
        ensureChannel(context)
        firing = AlarmKind.LOW
        BleLog.log("alarm fireWatchTest snooze=$snoozeMinutes")
        deliver(context, AlarmKind.LOW, 65, snoozeMinutes, unit, WatchMode.GENTLE_FIRST, test = true)
    }

    private fun fire(
        context: Context,
        kind: AlarmKind,
        mgDl: Int,
        snoozeMinutes: Int,
        unit: GlucoseUnit = GlucoseUnit.MG_DL,
    ) {
        val app = context.applicationContext
        val full = Intent(app, AlarmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(EXTRA_KIND, kind.name)
            .putExtra(EXTRA_MGDL, mgDl)
            .putExtra(EXTRA_UNIT, unit.name)
            .putExtra(EXTRA_SNOOZE_MIN, snoozeMinutes)
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val fullPi = PendingIntent.getActivity(app, 1, full, piFlags)
        val snoozePi = PendingIntent.getBroadcast(
            app, 2,
            Intent(app, AlarmActionReceiver::class.java).setAction(ACTION_SNOOZE)
                .putExtra(EXTRA_KIND, kind.name).putExtra(EXTRA_SNOOZE_MIN, snoozeMinutes),
            piFlags,
        )
        val stopPi = PendingIntent.getBroadcast(
            app, 3,
            Intent(app, AlarmActionReceiver::class.java).setAction(ACTION_STOP).putExtra(EXTRA_KIND, kind.name),
            piFlags,
        )
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setContentTitle(app.getString(titleRes(kind)))
            .setContentText(unit.formatWithUnit(mgDl))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullPi, true)
            .setContentIntent(fullPi)
            // Android 14+ lets the user swipe away even an ongoing notification. Treat that as
            // Snooze: it silences the ringing this notification holds, and still re-alerts if the
            // value stays out of range.
            .setDeleteIntent(snoozePi)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_recent_history,
                    app.getString(R.string.alarm_action_snooze),
                    snoozePi,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    app.getString(R.string.alarm_action_stop),
                    stopPi,
                ).build(),
            )
            .build()
        // Android launches a full-screen intent only over a dark screen or a bare lock screen. With
        // the screen on and the lock screen out of the way (unlocked, or covered by the red standby)
        // it shows a heads-up instead. Launch the alarm screen first in those cases and only post
        // the notification if that launch is not confirmed, so the popup and the full-screen alarm
        // never show together.
        if (shouldLaunchDirectly(app) && launchDirectly(app, full, kind, notification)) return
        postNotification(app, notification, kind, mgDl)
    }

    private fun cancel(context: Context) {
        notificationManager(context.applicationContext).cancel(NOTIF_ID)
    }

    private fun launchDirectly(
        app: Context,
        full: Intent,
        kind: AlarmKind,
        fallbackNotification: Notification,
    ): Boolean {
        val token = launchTokens.incrementAndGet()
        val directIntent = Intent(full).putExtra(EXTRA_DIRECT_LAUNCH_TOKEN, token)
        pendingDirectLaunchToken = token
        val launched = runCatching { app.startActivity(directIntent) }
            .onSuccess { BleLog.log("alarm direct launch attempted kind=$kind token=$token") }
            .onFailure { BleLog.log("alarm direct launch failed: ${it.message}") }
            .isSuccess
        if (!launched) {
            if (pendingDirectLaunchToken == token) pendingDirectLaunchToken = 0L
            return false
        }
        mainHandler.postDelayed({
            if (pendingDirectLaunchToken == token && firing == kind) {
                pendingDirectLaunchToken = 0L
                BleLog.log("alarm direct launch not confirmed; posting notification fallback kind=$kind")
                postNotification(app, fallbackNotification, kind, null)
            }
        }, DIRECT_LAUNCH_FALLBACK_DELAY_MS)
        return true
    }

    private fun postNotification(app: Context, notification: Notification, kind: AlarmKind, mgDl: Int?) {
        val nm = notificationManager(app)
        // The notification may never become the full-screen alarm (heads-up over an app on the
        // lock screen, full-screen permission revoked...) and its channel sound can be muted, so
        // it rings on its own until answered. Only when it can actually show: its Snooze/Stop
        // actions and swipe-to-snooze are what end this ringing.
        val ring = canShowAlarmNotification(nm)
        if (ring) startFeedback(app, NOTIFICATION_FEEDBACK_OWNER)
        runCatching { nm.notify(NOTIF_ID, notification) }
            .onSuccess {
                val suffix = if (mgDl != null) " mgdl=$mgDl" else ""
                BleLog.log("alarm notification posted kind=$kind$suffix ring=$ring")
            }
            .onFailure {
                BleLog.log("alarm notify FAILED: ${it.message}")
                releaseFeedback(NOTIFICATION_FEEDBACK_OWNER)
            }
    }

    private fun canShowAlarmNotification(nm: NotificationManager): Boolean = runCatching {
        nm.areNotificationsEnabled() &&
            (nm.getNotificationChannel(CHANNEL_ID)?.importance ?: NotificationManager.IMPORTANCE_NONE) !=
            NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    private fun shouldLaunchDirectly(context: Context): Boolean {
        val app = context.applicationContext
        val interactive = runCatching {
            (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        }.getOrDefault(false)
        val locked = runCatching {
            (app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        }.getOrDefault(true)
        // The red standby shows over the lock screen, so the keyguard reads as locked behind it.
        val standby = StandbyController.isShowing
        BleLog.log("alarm route interactive=$interactive locked=$locked standby=$standby")
        return interactive && (!locked || standby)
    }

    private fun ensureChannel(context: Context) {
        if (channelEnsured) return
        channelEnsured = true
        val nm = notificationManager(context.applicationContext)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.alarm_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.alarm_channel_desc)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 300, 500, 300, 500)
            setBypassDnd(true)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), attrs)
        }
        nm.createNotificationChannel(channel)
    }

    private fun notificationManager(context: Context): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun minuteOfDay(ms: Long): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = ms }
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }

    /** Shared with [AlarmActivity] so the notification and the full-screen alarm always match. */
    fun titleRes(kind: AlarmKind): Int = when (kind) {
        AlarmKind.URGENT_LOW -> R.string.alarm_title_urgent_low
        AlarmKind.LOW -> R.string.alarm_title_low
        AlarmKind.HIGH -> R.string.alarm_title_high
        AlarmKind.PERSISTENT_HIGH -> R.string.alarm_title_persistent_high
        AlarmKind.PERSISTENT_LOW -> R.string.alarm_title_persistent_low
    }

    private const val DIRECT_LAUNCH_FALLBACK_DELAY_MS = 1_500L
    private const val NO_FEEDBACK_OWNER = 0L
    /** The alarm notification's hold on the sound; alarm screens use ids from [newFeedbackOwner]. */
    private const val NOTIFICATION_FEEDBACK_OWNER = -1L
}

/** Handles the Snooze/Stop buttons on the alarm notification. */
class AlarmActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val kind = runCatching { AlarmKind.valueOf(intent.getStringExtra(GlucoseAlarmManager.EXTRA_KIND) ?: "") }.getOrNull() ?: return
        when (intent.action) {
            GlucoseAlarmManager.ACTION_SNOOZE ->
                GlucoseAlarmManager.snooze(context, kind, intent.getIntExtra(GlucoseAlarmManager.EXTRA_SNOOZE_MIN, 30))
            GlucoseAlarmManager.ACTION_STOP ->
                GlucoseAlarmManager.stop(context, kind)
        }
    }
}

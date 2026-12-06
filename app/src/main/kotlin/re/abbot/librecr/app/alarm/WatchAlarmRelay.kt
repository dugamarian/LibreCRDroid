package re.abbot.librecr.app.alarm

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject
import re.abbot.librecr.app.data.GlucoseUnit
import re.abbot.librecr.app.log.BleLog
import re.abbot.librecr.app.wear.WearDataSync
import java.util.concurrent.atomic.AtomicLong

/**
 * Hands glucose alarms to the watch for the gentle night wake.
 *
 * Inside the night hours a non-urgent alarm rings on the watch first, with short, soft taps that
 * build up. The phone stays quiet and rings itself only if no watch took the message or nobody
 * answered there within [ESCALATE_AFTER_MS]. An urgent low rings on both at once, the watch at
 * full strength. Snooze/Stop pressed on the watch arrive through [onAnswer]; an answer on the
 * phone, or the value returning to range, dismisses the watch.
 */
internal object WatchAlarmRelay {
    /** How long the watch alone gets to wake the user before the phone rings too. */
    const val ESCALATE_AFTER_MS = 10 * 60_000L
    private const val ANSWER_STOP = "stop"

    private data class Ringing(val token: Long, val kind: AlarmKind, val snoozeMinutes: Int, val test: Boolean)

    private val tokens = AtomicLong()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    // Guarded by [lock].
    private var current: Ringing? = null
    private var escalation: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Rings [kind] on the watch. With [onNoAnswer] the phone waits for the watch: it is run on the
     * main thread if the watch can't be reached or nobody answers there in time, and is dropped as
     * soon as the alarm is answered or dismissed.
     */
    fun ring(
        context: Context,
        kind: AlarmKind,
        mgDl: Int,
        unit: GlucoseUnit,
        snoozeMinutes: Int,
        gentle: Boolean,
        test: Boolean = false,
        onNoAnswer: (() -> Unit)? = null,
    ) {
        val app = context.applicationContext
        val token = tokens.incrementAndGet()
        synchronized(lock) {
            cancelEscalationLocked()
            current = Ringing(token, kind, snoozeMinutes, test)
            if (onNoAnswer != null) {
                // The escalation is a plain delayed callback; keep the CPU up so a dozing phone
                // can't stretch the minute.
                acquireWakeLockLocked(app)
                val runnable = Runnable { escalate(token, "no answer on the watch", onNoAnswer) }
                escalation = runnable
                mainHandler.postDelayed(runnable, ESCALATE_AFTER_MS)
            }
        }
        val payload = JSONObject()
            .put("token", token)
            .put("kind", kind.name)
            .put("mgDl", mgDl)
            .put("unit", unit.name)
            .put("gentle", gentle)
            .toString()
            .toByteArray()
        WearDataSync.sendAlarm(app, WearDataSync.PATH_ALARM_RING, payload) { delivered ->
            BleLog.log("alarm watch ring token=$token kind=$kind gentle=$gentle delivered=$delivered")
            if (!delivered && onNoAnswer != null) escalate(token, "watch unreachable", onNoAnswer)
        }
    }

    /**
     * Silences the watch and drops a pending escalation: the alarm was answered on the phone, or
     * the value is back in range. A test alarm survives a return to range ([includeTest] false).
     */
    fun dismiss(context: Context, reason: String, includeTest: Boolean = true) {
        val token = synchronized(lock) {
            val ringing = current ?: return
            if (ringing.test && !includeTest) return
            cancelEscalationLocked()
            current = null
            ringing.token
        }
        val payload = JSONObject().put("token", token).toString().toByteArray()
        WearDataSync.sendAlarm(context.applicationContext, WearDataSync.PATH_ALARM_DISMISS, payload)
        BleLog.log("alarm watch dismiss token=$token ($reason)")
    }

    /** Snooze or Stop pressed on the watch. */
    fun onAnswer(context: Context, bytes: ByteArray) {
        val json = runCatching { JSONObject(String(bytes)) }.getOrNull() ?: return
        val token = json.optLong("token", 0L)
        val action = json.optString("action")
        val ringing = synchronized(lock) { current?.takeIf { it.token == token } }
        if (ringing == null) {
            BleLog.log("alarm watch answer ignored: token=$token is not the current alarm")
            return
        }
        BleLog.log("alarm watch answer token=$token action=$action")
        // Both clear [current] through dismiss(), which also cancels the escalation.
        if (action == ANSWER_STOP) {
            GlucoseAlarmManager.stop(context, ringing.kind)
        } else {
            GlucoseAlarmManager.snooze(context, ringing.kind, ringing.snoozeMinutes)
        }
    }

    private fun escalate(token: Long, reason: String, onNoAnswer: () -> Unit) {
        synchronized(lock) {
            val pending = escalation ?: return
            if (current?.token != token) return
            mainHandler.removeCallbacks(pending)
            escalation = null
            releaseWakeLockLocked()
        }
        BleLog.log("alarm watch escalate token=$token ($reason)")
        mainHandler.post {
            // An answer can still land between the decision above and this callback.
            val stillRinging = synchronized(lock) { current?.token == token }
            if (stillRinging) onNoAnswer() else BleLog.log("alarm watch escalation dropped: answered meanwhile")
        }
    }

    private fun cancelEscalationLocked() {
        escalation?.let(mainHandler::removeCallbacks)
        escalation = null
        releaseWakeLockLocked()
    }

    private fun acquireWakeLockLocked(app: Context) {
        if (wakeLock?.isHeld == true) return
        wakeLock = runCatching {
            (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GlucoRitm:WatchAlarmEscalation")
                .apply {
                    setReferenceCounted(false)
                    acquire(ESCALATE_AFTER_MS + 15_000L)
                }
        }.getOrNull()
    }

    private fun releaseWakeLockLocked() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }
}

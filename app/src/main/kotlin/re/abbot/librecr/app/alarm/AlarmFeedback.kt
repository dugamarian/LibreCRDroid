package re.abbot.librecr.app.alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import re.abbot.librecr.app.log.BleLog

/**
 * The alarm's looping sound and vibration, played straight through the audio and vibrator
 * services instead of as notification effects.
 *
 * Notification effects can be switched off underneath the app: while the Pixel Watch companion is
 * connected it asks Android to disable notification sound and vibration (see
 * `mListenersDisablingEffects` in `dumpsys notification`), and that silences the alarm channel too,
 * USAGE_ALARM or not. An alarm that only reaches the user as a notification is then a mute
 * heads-up. Sound and vibration started here are not notification effects, so they still ring.
 *
 * Not thread-safe: [GlucoseAlarmManager] drives it from the main thread only.
 */
internal class AlarmFeedback(context: Context) {
    private val app = context.applicationContext
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null

    val active: Boolean get() = ringtone != null || vibrator != null

    fun start() {
        if (active) return
        ringtone = runCatching {
            RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))?.apply {
                audioAttributes = ALARM_AUDIO
                isLooping = true
                play()
            }
        }.onFailure { BleLog.log("alarm sound failed: ${it.message}") }.getOrNull()
        vibrator = runCatching { defaultVibrator().also { vibrate(it) } }
            .onFailure { BleLog.log("alarm vibration failed: ${it.message}") }
            .getOrNull()
    }

    fun stop() {
        runCatching { ringtone?.stop() }
        runCatching { vibrator?.cancel() }
        ringtone = null
        vibrator = null
    }

    private fun defaultVibrator(): Vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

    private fun vibrate(vibrator: Vibrator) {
        val effect = VibrationEffect.createWaveform(VIBRATION_PATTERN, 0)
        // Alarm usage keeps vibrating in silent mode, under battery saver and from the background,
        // all of which drop a vibration that carries no usage.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, ALARM_AUDIO)
        }
    }

    private companion object {
        val ALARM_AUDIO: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val VIBRATION_PATTERN = longArrayOf(0, 600, 400)
    }
}

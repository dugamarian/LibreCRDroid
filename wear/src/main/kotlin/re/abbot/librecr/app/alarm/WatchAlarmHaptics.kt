package re.abbot.librecr.app.alarm

import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator

/**
 * The watch alarm's vibration.
 *
 * Gentle: short taps that grow stronger and closer together, then repeat at the final level.
 * Strong (urgent low): a firm buzz every second at once.
 *
 * Taps are plain amplitude steps, played at the motor's own (resonant) frequency. Android 16
 * envelope taps were tried first and measured on the Pixel Watch 4: their perceptual intensity
 * 0.6–0.85 came out at 4–8% of the motor's amplitude under the "Low" alarm-vibration setting,
 * i.e. nothing to feel. An explicit amplitude is predictable; the system still scales it by the
 * watch's "Alarm vibration" strength setting.
 */
internal object WatchAlarmHaptics {
    private const val TAP_START_PERIOD_MS = 5_000L
    private const val TAP_FINAL_PERIOD_MS = 1_000L
    private const val TAP_MS = 150L
    /** On/off-only motors play every pulse at full strength, so their tap is kept shorter. */
    private const val ON_OFF_TAP_MS = 60L
    private const val RAMP_STEPS = 8
    private const val TAP_START_AMPLITUDE = 125
    private const val TAP_FINAL_AMPLITUDE = 255
    private const val STRONG_ON_MS = 600L
    private const val STRONG_OFF_MS = 400L

    /** Plays the alarm vibration and returns which rendering was used, for the log. */
    fun play(vibrator: Vibrator, gentle: Boolean): String {
        if (!vibrator.hasVibrator()) return "no vibrator"
        if (!gentle) {
            vibrate(vibrator, strongRepeating())
            return "strong"
        }
        val amplitudeControl = vibrator.hasAmplitudeControl()
        vibrate(vibrator, taps(amplitudeControl))
        return if (amplitudeControl) "taps" else "on-off taps"
    }

    /** Keep each tap the same length and repeat the final tap and pause until the alarm is dismissed. */
    private fun taps(amplitudeControl: Boolean): VibrationEffect {
        val tapMs = if (amplitudeControl) TAP_MS else ON_OFF_TAP_MS
        val timings = mutableListOf(0L)
        val amplitudes = mutableListOf(0)
        for (step in 0..RAMP_STEPS) {
            val periodMs = TAP_START_PERIOD_MS - (TAP_START_PERIOD_MS - TAP_FINAL_PERIOD_MS) * step / RAMP_STEPS
            timings += tapMs
            amplitudes += if (amplitudeControl) {
                TAP_START_AMPLITUDE + (TAP_FINAL_AMPLITUDE - TAP_START_AMPLITUDE) * step / RAMP_STEPS
            } else {
                VibrationEffect.DEFAULT_AMPLITUDE
            }
            timings += periodMs - tapMs
            amplitudes += 0
        }
        return VibrationEffect.createWaveform(timings.toLongArray(), amplitudes.toIntArray(), timings.size - 2)
    }

    private fun strongRepeating(): VibrationEffect =
        VibrationEffect.createWaveform(longArrayOf(0, STRONG_ON_MS, STRONG_OFF_MS), intArrayOf(0, 255, 0), 1)

    private fun vibrate(vibrator: Vibrator, effect: VibrationEffect) {
        // Alarm usage keeps vibrating in silent mode, under battery saver and from the background.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(
                effect,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
        }
    }
}

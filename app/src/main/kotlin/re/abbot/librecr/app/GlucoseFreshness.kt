package re.abbot.librecr.app

const val GLUCOSE_STALE_AFTER_MS = 6 * 60_000L

/**
 * Watch-relayed readings carry the watch's clock, and two devices on automatic time can still
 * disagree by seconds: Android steps the system clock only when it is more than 2 s off, so after a
 * reboot one side may stay that far behind. A timestamp at most this far ahead of the phone is that
 * skew, not corruption, and counts as just measured. One sensor minute caps how much fresher than it
 * really is a skewed reading can appear.
 */
const val GLUCOSE_CLOCK_SKEW_TOLERANCE_MS = 60_000L

fun isFreshGlucose(
    receivedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
): Boolean =
    receivedAtMs > 0L && nowMs - receivedAtMs < GLUCOSE_STALE_AFTER_MS

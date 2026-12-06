package re.abbot.librecr.app.alarm

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import re.abbot.librecr.app.R

/**
 * Full-screen watch alarm over the watch face: the value and Snooze / Stop. Started by
 * [WatchGlucoseAlarm.ring] (Wear OS has no full-screen intents) or from the alarm notification.
 * Keeps the screen on while the alarm rings, which also keeps the app alive for the vibration,
 * and closes as soon as the alarm ends, wherever it was answered.
 */
class WatchAlarmActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val alarm by WatchGlucoseAlarm.ringing.collectAsState()
            val current = alarm
            LaunchedEffect(current == null) { if (current == null) finish() }
            if (current != null) {
                WatchAlarmScreen(
                    alarm = current,
                    onSnooze = { WatchGlucoseAlarm.answer(this, snooze = true, token = current.token) },
                    onStop = { WatchGlucoseAlarm.answer(this, snooze = false, token = current.token) },
                )
            }
        }
    }
}

@Composable
private fun WatchAlarmScreen(alarm: WatchGlucoseAlarm.Ringing, onSnooze: () -> Unit, onStop: () -> Unit) {
    val accent = when {
        alarm.kind == "URGENT_LOW" -> Color(0xFFFF5252)
        alarm.kind.endsWith("LOW") -> Color(0xFFFF8A50)
        else -> Color(0xFFFFC145)
    }
    MaterialTheme(colorScheme = darkColorScheme(background = Color.Black, surface = Color.Black)) {
        Surface(Modifier.fillMaxSize(), color = Color.Black) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    stringResource(WatchGlucoseAlarm.titleRes(alarm.kind)),
                    color = accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(alarm.unit.format(alarm.mgDl), color = accent, fontSize = 44.sp, fontWeight = FontWeight.Bold)
                Text(alarm.unit.label, color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSnooze,
                        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) {
                        Text(stringResource(R.string.watch_alarm_snooze), fontSize = 14.sp)
                    }
                    OutlinedButton(onClick = onStop, contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text(stringResource(R.string.watch_alarm_stop), color = Color.White, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

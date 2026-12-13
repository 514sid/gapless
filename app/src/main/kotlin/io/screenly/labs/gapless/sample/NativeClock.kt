package io.screenly.labs.gapless.sample

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.screenly.labs.gapless.GaplessAsset
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A clock drawn in Compose, shown as a [GaplessAsset.Content]. It keeps itself current; the
 * library only places it and cuts to it.
 */
@Composable
fun NativeClock() {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000 - System.currentTimeMillis() % 1_000)
            now = System.currentTimeMillis()
        }
    }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(now)),
            color = Color.White,
            fontSize = 48.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
        Text(
            SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(Date(now)),
            color = Color(0xFFB0BEC5),
            fontSize = 22.sp,
            maxLines = 1,
        )
        Text("native Compose", color = Color(0xFF80CBC4), fontSize = 20.sp)
    }
}

/**
 * The clock as an asset. One object for the app's lifetime, so playing it again counts as the same
 * asset and stays on screen.
 */
val nativeClockAsset = GaplessAsset.Content(id = "native_clock", content = { NativeClock() }, backgroundColor = 0xFF263238.toInt())

package io.screenly.labs.gapless.devicetest

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessDecoders
import io.screenly.labs.gapless.GaplessDiagnostics
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import io.screenly.labs.gapless.GaplessPlayer
import io.screenly.labs.gapless.GaplessRotation
import io.screenly.labs.gapless.GaplessVideoConfig

/**
 * Hosts a scenario's [GaplessPlayer]s full screen, stacked in order, with nothing else drawn. They
 * share one [GaplessDecoders].
 */
@OptIn(GaplessDiagnosticsApi::class)
class ScenarioActivity : ComponentActivity() {
    /** The players' video config. Changing it while playing applies it in place or rebuilds the players. */
    val videoConfig = mutableStateOf(GaplessVideoConfig())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Shows a player for each of [players]: a controller and what its player reports to. */
    fun show(
        players: List<Pair<GaplessController, GaplessDiagnostics>>,
        decoders: GaplessDecoders,
        rotation: GaplessRotation = GaplessRotation.Deg0,
    ) {
        setContent {
            Box(Modifier.fillMaxSize()) {
                for ((controller, diagnostics) in players) {
                    GaplessPlayer(
                        controller, diagnostics, Modifier.fillMaxSize(),
                        rotation = rotation, videoConfig = videoConfig.value, decoders = decoders,
                    )
                }
            }
        }
    }
}

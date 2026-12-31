package guarita.app

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.provider.Settings
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Tela cheia: [on] diz se esta, [toggle] entra ou sai. */
internal class Full(val on: Boolean, val toggle: () -> Unit)

/**
 * Tela cheia pelo botao ou so deitando o celular. Depois do botao, a tela volta a seguir o celular quando ele
 * chega na posicao pedida, menos com a rotacao travada: ai vale o botao. Em tablet, deitado nao basta.
 */
@Composable internal fun rememberFull(): Full {
    val activity = LocalContext.current as ComponentActivity; val now = LocalConfiguration.current
    val tablet = now.smallestScreenWidthDp >= 600; var asked by remember { mutableStateOf(false) }; var want by remember { mutableIntStateOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) }
    val on = if (tablet) asked else now.orientation == Configuration.ORIENTATION_LANDSCAPE
    val toggle = { if (tablet) asked = !asked else want = if (on) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
    LaunchedEffect(want) { activity.requestedOrientation = want }
    DisposableEffect(want) {
        val follow = object : OrientationEventListener(activity) { override fun onOrientationChanged(angle: Int) {
            if (angle < 0 || Settings.System.getInt(activity.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 0) return
            val side = angle in 60..120 || angle in 240..300; val up = angle <= 30 || angle >= 330
            if (if (want == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) up else side) want = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } }
        if (want != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) follow.enable()
        onDispose { follow.disable() }
    }
    DisposableEffect(on) {
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (on) { bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; bars.hide(WindowInsetsCompat.Type.systemBars()) }
        onDispose { bars.show(WindowInsetsCompat.Type.systemBars()) }
    }
    DisposableEffect(Unit) { onDispose { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED } }
    BackHandler(on) { toggle() }
    return Full(on, toggle)
}

package dev.steven.s3control.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

// The pages of Android's own settings that YABA sends people to, one copy for every screen.

/** This app's own settings page: "Permissions" lives there. Does nothing when the phone has no such page. */
internal fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/** Whether Android exempts YABA from battery optimisation; checked again each time the screen resumes. */
@Composable
internal fun rememberBatteryUnrestricted(): Boolean {
    val context = LocalContext.current
    fun check() = context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
    var unrestricted by remember { mutableStateOf(check()) }
    LifecycleResumeEffect(Unit) {
        unrestricted = check()
        onPauseOrDispose { }
    }
    return unrestricted
}

/** Android's list of apps exempt from battery optimisation; the app's own settings page where the phone has none. */
internal fun openBatterySettings(context: Context) {
    try {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    } catch (_: ActivityNotFoundException) {
        openAppSettings(context)
    }
}

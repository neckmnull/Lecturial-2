package com.rassvet.lecturial.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.rassvet.lecturial.LecturialApplication
import com.rassvet.lecturial.data.navigator.LessonWifi

internal const val LESSON_WIFI_TEXT =
    "Во время пары в корпусе телефон на 20-й и 55-й минуте делает в фоне по одному скану Wi-Fi и " +
        "привязывает их к аудитории пары по расписанию. Отправляется вместе с остальными, без имени, номера телефона " +
        "и времени. Для этого Android попросит доступ к местоположению «Разрешить всегда». Выключить можно в настройках"

/**
 * Turns the «во время пар» collecting on: asks for the location first if needed, then for «all the time»
 * (on Android 11+ the system opens its settings page for that). Declining leaves it off.
 */
@Composable
internal fun rememberLessonWifiEnabler(): (Boolean) -> Unit {
    val context = LocalContext.current
    val contributions = (context.applicationContext as? LecturialApplication)?.radioContributions
    val set by rememberUpdatedState { on: Boolean ->
        contributions?.setLessons(on)
        LessonWifi.schedule(context)
    }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { set(it) }
    val foreground = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        when {
            result[Manifest.permission.ACCESS_FINE_LOCATION] != true -> set(false)
            LessonWifi.granted(context) -> set(true)
            else -> background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }
    return { on ->
        when {
            !on || LessonWifi.granted(context) -> set(on)
            fineGranted(context) -> background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            else -> foreground.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }
}

/** Fine location given but not «all the time» (Android 10+, where the two are asked apart). */
private fun fineGranted(context: Context) = Build.VERSION.SDK_INT >= 29 &&
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

/** Asked once of those who already help the navigator. */
@Composable
internal fun LessonWifiPrompt(onAnswer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { Text("Помогать и во время пар?") },
        text = { Text(LESSON_WIFI_TEXT) },
        confirmButton = { TextButton(onClick = { onAnswer(true) }) { Text("Разрешить") } },
        dismissButton = { TextButton(onClick = { onAnswer(false) }) { Text("Не сейчас") } },
    )
}

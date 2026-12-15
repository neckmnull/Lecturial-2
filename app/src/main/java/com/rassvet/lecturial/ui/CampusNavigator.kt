package com.rassvet.lecturial.ui

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gmcnav.navi.NaviColors
import com.gmcnav.navi.NaviScreen
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.rassvet.lecturial.LecturialApplication
import com.rassvet.lecturial.data.navigator.NavigatorPack

/**
 * НТУ Навигатор, built into Lecturial (the `navigator` module, by its author): walks people through the main building.
 * It lives in the «Навигатор» tab; Lecturial hands it a room and its current colours, it builds the route from where
 * the phone is and leads the way.
 */
internal object CampusNavigator {
    /** The navigator's sensors and Wi-Fi scanning need Android 10. */
    val isAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
}

/**
 * The tab's navigator screen: made on the first visit or «Как пройти», then kept while the main screen lives, so
 * leaving the tab keeps the map, the route and the guidance (positioning pauses while the tab is hidden).
 */
internal class CampusNavigatorHolder(private val activity: Activity) {
    var screen by mutableStateOf<NaviScreen?>(null)
        private set
    var colors: NaviColors? = null
    /** The tab's slide-in has finished: the live map is shown instead of [snapshot]. */
    var settled by mutableStateOf(false)
    /** The map as it was last left, slid in and out in its place (its GL surface can't move with the tab). */
    var snapshot by mutableStateOf<ImageBitmap?>(null)
        private set
    var pendingRoom by mutableStateOf<String?>(null)
        private set
    private var afterSnapshot: (() -> Unit)? = null
    private var snapshotGeneration = 0

    /** Takes a [snapshot] of the live map, then [then] (which switches the tab). */
    fun leave(then: () -> Unit) {
        val live = screen
        if (live == null || !settled) { then(); return }
        val capturing = afterSnapshot != null
        afterSnapshot = then
        if (capturing) return
        val generation = ++snapshotGeneration
        live.snapshot(SNAPSHOT_SCALE) { bitmap ->
            if (generation != snapshotGeneration) return@snapshot
            bitmap?.let { snapshot = it.asImageBitmap() }
            val next = afterSnapshot
            afterSnapshot = null
            next?.invoke()
        }
    }
    fun cancelLeave() {
        snapshotGeneration++
        afterSnapshot = null
    }

    /** Queue the destination; constructing the Android/GL view waits for the tab animation. */
    fun routeTo(room: String) {
        pendingRoom = room
        snapshot = null
    }
    var askPermissions: (Array<String>) -> Unit = {}
    var pickFile: (Intent) -> Unit = {}

    /** Opens the map with the queued room («α4.1», «К9»); the navigator's extra «to» is a search query. */
    fun open() {
        val room = pendingRoom
        pendingRoom = null
        if (screen != null && room == null) return
        val request = request()
        if (room != null) request.putExtra("to", room)
        screen?.onNewIntent(request) ?: create(request)
    }

    /** Lecturial's colours changed: an open navigator is rebuilt in them. */
    fun recolor() {
        snapshot = null
        screen?.onNewIntent(request())
    }

    fun release(forGood: Boolean) {
        cancelLeave()
        snapshot = null
        screen?.let { destroy(it, forGood) }
        screen = null
    }

    private fun request() = Intent().apply { colors?.let { putExtra(NaviColors.EXTRA, it.toBundle()) } }

    private fun create(request: Intent) {
        lateinit var made: NaviScreen
        made = NaviScreen(
            host = activity,
            intent = request,
            askPermissions = { askPermissions(it) },
            pickFile = { pickFile(it) },
            onRecreate = { if (screen === made) { destroy(made, forGood = false); create(made.intent) } },
        )
        made.onCreate()
        screen = made
    }

    private fun destroy(old: NaviScreen, forGood: Boolean) {
        old.onPause(); old.onStop(); old.onDestroy(release = forGood)
        (old.root.parent as? ViewGroup)?.removeView(old.root)
    }
}

/** The tab's navigator, or null where it can't run (before Android 10) or isn't turned on ([enabled], a beta). */
@Composable
internal fun rememberCampusNavigator(enabled: Boolean): CampusNavigatorHolder? {
    val activity = LocalActivity.current
    if (!enabled || !CampusNavigator.isAvailable || activity == null) return null
    val holder = remember(activity) { CampusNavigatorHolder(activity) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        holder.screen?.onPermissionsResult()
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) holder.screen?.onFileResult(result.data)
    }
    holder.askPermissions = { permissions.launch(it) }
    holder.pickFile = { files.launch(it) }
    val colors = MaterialTheme.colorScheme.forNavigator()
    holder.colors = colors
    LaunchedEffect(colors) { holder.recolor() }
    DisposableEffect(holder) {
        // A theme or language change rebuilds Lecturial (turning the phone doesn't): the models stay in memory for it.
        onDispose { holder.release(forGood = !activity.isChangingConfigurations) }
    }
    return holder
}

/**
 * The live navigator, under the tabs' content and kept in place once made: leaving the tab only hides it, so its map
 * (GL context and floors) and route stay ready and coming back costs nothing. Made on the first [visible], once the
 * tab's slide-in is over, so the work of building it doesn't stutter the animation. While hidden it takes no touches,
 * scans or location. Back closes its sheets and route first, then calls [onLeave].
 */
@Composable
internal fun CampusNavigatorLayer(holder: CampusNavigatorHolder, visible: Boolean, ready: Boolean, onLeave: () -> Unit) {
    val contributions = (LocalContext.current.applicationContext as LecturialApplication).radioContributions
    val asked by contributions.asked.collectAsState()
    if (visible && ready && contributions.available && !asked) {
        AlertDialog(
            onDismissRequest = { contributions.setEnabled(false) },
            title = { Text("Помочь навигатору?") },
            text = { Text("Навигатор учится на поездках: там, где он уверен в месте, телефон запоминает уровни Wi-Fi и раз в день отправляет их без имени, номера телефона и времени. Так карта сигналов становится точнее для всех. Можно выключить в настройках, неотправленное сотрётся.") },
            confirmButton = { TextButton(onClick = { contributions.setEnabled(true) }) { Text("Помогать") } },
            dismissButton = { TextButton(onClick = { contributions.setEnabled(false) }) { Text("Не сейчас") } },
        )
    }
    val helping by contributions.enabled.collectAsState()
    val lessonsAsked by contributions.lessonsAsked.collectAsState()
    val enableLessons = rememberLessonWifiEnabler()
    if (visible && ready && asked && helping && !lessonsAsked) LessonWifiPrompt(onAnswer = enableLessons)
    // ready: the building data is here (a signed-in LKS account, NavigatorPack); a queued room waits for it
    LaunchedEffect(visible, holder.pendingRoom, ready) { if (visible && ready) holder.open() }
    val screen = holder.screen ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(screen, lifecycle, visible) {
        if (!visible) return@DisposableEffect onDispose { }
        // Replays the events up to the current state, so a tab opened in a resumed app starts at once.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> screen.onStart()
                Lifecycle.Event.ON_RESUME -> screen.onResume()
                Lifecycle.Event.ON_PAUSE -> screen.onPause()
                Lifecycle.Event.ON_STOP -> screen.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            screen.onPause(); screen.onStop()
        }
    }
    BackHandler(enabled = visible) { if (!screen.goBack()) holder.leave(onLeave) }
    // The keyboard is measured from the window's bottom; the tab ends above Lecturial's bottom bar.
    val ime = WindowInsets.ime.getBottom(LocalDensity.current)
    var belowTab by remember { mutableIntStateOf(0) }
    LaunchedEffect(screen, ime, belowTab) { screen.setIme((ime - belowTab).coerceAtLeast(0)) }
    // The surface needs a couple of frames to show the map again: the snapshot stays over it until then.
    var covered by remember(screen, visible) { mutableStateOf(true) }
    LaunchedEffect(screen, visible) {
        if (visible) {
            repeat(3) { withFrameNanos { } }
            covered = false
        }
    }
    Box(Modifier.fillMaxSize()) {
        key(screen) {
            AndroidView(
                factory = { screen.root.also { (it.parent as? ViewGroup)?.removeView(it) } },
                update = { it.visibility = if (visible) View.VISIBLE else View.INVISIBLE },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("campus-navigator")
                    .onGloballyPositioned { belowTab = (it.findRootCoordinates().size.height - it.boundsInRoot().bottom).toInt() },
            )
        }
        if (visible && covered) holder.snapshot?.let { NavigatorPicture(it) }
    }
}

/**
 * What the «Навигатор» tab shows while it slides in or out: the map as it was left, or the map's ground and a loading
 * indicator before the first visit. Once [settled], nothing: the live map under it shows through.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CampusNavigatorPlaceholder(holder: CampusNavigatorHolder, settled: Boolean) {
    if (settled && holder.screen != null) {
        // Keep the transition's measured size stable when its picture gives way to the live layer.
        Box(Modifier.fillMaxSize())
        return
    }
    val snapshot = holder.snapshot
    if (snapshot != null) {
        NavigatorPicture(snapshot)
    } else {
        val colors = MaterialTheme.colorScheme
        // The navigator's own map ground (see Ya.MAP_BG), so its loading screen follows without a flash.
        val ground = if (colors.surface.luminance() < 0.5f) colors.surface else Color(0xFFECEFEA)
        Box(Modifier.fillMaxSize().background(ground), contentAlignment = Alignment.Center) { LoadingIndicator() }
    }
}

/**
 * The tab before the building data is on the phone: the navigator opens only for a signed-in LKS account
 * (the data is the university's and isn't public). Sign-in, loading, or what went wrong with a retry.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CampusNavigatorGate(state: NavigatorPack.State, onRetry: () -> Unit) {
    val lks = (LocalContext.current.applicationContext as LecturialApplication).lks
    var signingIn by rememberSaveable { mutableStateOf(false) }
    if (signingIn) {
        LksLoginScreen(onSignedIn = { cookies -> lks.connect(cookies); signingIn = false }, onClose = { signingIn = false })
        return
    }
    Column(
        Modifier.fillMaxSize().padding(32.dp).testTag("navigator-gate"),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Навигатор по корпусу", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        when (state) {
            NavigatorPack.State.NeedLks -> {
                Text(
                    "Карта корпуса открывается после входа в личный кабинет студента (ЛКС). Войдите — и она загрузится.",
                    style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                )
                Button(onClick = { signingIn = true }) { Text("Войти в ЛКС") }
            }
            NavigatorPack.State.Loading, NavigatorPack.State.Ready -> {
                LoadingIndicator()
                Text("Загружаю карту корпуса…", style = MaterialTheme.typography.bodyLarge)
            }
            is NavigatorPack.State.Failed -> {
                Text(state.message, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                Button(onClick = onRetry) { Text("Повторить") }
            }
        }
    }
}

@Composable
private fun NavigatorPicture(picture: ImageBitmap) {
    Image(picture, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
}

/** Half size: enough for a picture that only slides by, and a quarter of the memory. */
private const val SNAPSHOT_SCALE = 0.5f

/** The Material 3 roles the navigator paints itself with. */
internal fun ColorScheme.forNavigator() = NaviColors(
    primary = primary.toArgb(), onPrimary = onPrimary.toArgb(),
    primaryContainer = primaryContainer.toArgb(), onPrimaryContainer = onPrimaryContainer.toArgb(),
    secondaryContainer = secondaryContainer.toArgb(), onSecondaryContainer = onSecondaryContainer.toArgb(),
    tertiary = tertiary.toArgb(), onTertiary = onTertiary.toArgb(), tertiaryContainer = tertiaryContainer.toArgb(), onTertiaryContainer = onTertiaryContainer.toArgb(),
    error = error.toArgb(), errorContainer = errorContainer.toArgb(), onErrorContainer = onErrorContainer.toArgb(),
    surface = surface.toArgb(), surfaceContainerLow = surfaceContainerLow.toArgb(), surfaceContainer = surfaceContainer.toArgb(),
    surfaceContainerHigh = surfaceContainerHigh.toArgb(), surfaceContainerHighest = surfaceContainerHighest.toArgb(),
    onSurface = onSurface.toArgb(), onSurfaceVariant = onSurfaceVariant.toArgb(), outlineVariant = outlineVariant.toArgb(),
    dark = surface.luminance() < 0.5f,
)

/** Leads to a pair's room with the navigator; null where it can't run, and the pair shows no route. */
internal val LocalCampusRoute = compositionLocalOf<((String) -> Unit)?> { null }

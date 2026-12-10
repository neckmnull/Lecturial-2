package com.rassvet.lecturial

import android.animation.ValueAnimator
import android.content.Intent
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rassvet.lecturial.data.network.isSameAppUpdate
import com.rassvet.lecturial.notify.LessonAlerts
import com.rassvet.lecturial.model.AppUpdateState
import com.rassvet.lecturial.ui.LecturialApp
import com.rassvet.lecturial.ui.TutorActions
import androidx.compose.runtime.remember
import com.rassvet.lecturial.ui.ScheduleViewModel
import com.rassvet.lecturial.ui.theme.LecturialTheme
import com.rassvet.lecturial.ui.OpenLessonRequest
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import androidx.core.net.toUri

class MainActivity : ComponentActivity() {
    private val splashStartedAt = SystemClock.elapsedRealtime()
    private var pendingUpdate: AppUpdateState.ReadyToInstall? = null
    private var installationErrorHandler: ((AppUpdateState.ReadyToInstall, String) -> Unit)? = null
    private var openPlanRequest by mutableStateOf<OpenPlanRequest?>(null)
    private var openUpdatesKey by mutableLongStateOf(0L)
    private var openLessonRequest by mutableStateOf<OpenLessonRequest?>(null)
    private var openOutlookKey by mutableLongStateOf(0L)
    private var openStudyKey by mutableLongStateOf(0L)
    private var openPlanSequence = 0L
    private val unknownSourcesSettings = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val update = pendingUpdate ?: return@registerForActivityResult
        if (packageManager.canRequestPackageInstalls()) {
            openPackageInstaller(update)
        } else {
            reportInstallationError(update, "Разрешите Lecturial 2 устанавливать неизвестные приложения")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleNavigationIntent(intent)
        if (Build.VERSION.SDK_INT >= 31 && ValueAnimator.areAnimatorsEnabled()) {
            window.decorView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (SystemClock.elapsedRealtime() - splashStartedAt < 200L) return false
                    window.decorView.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
            })
        }
        enableEdgeToEdge()
        val app = application as LecturialApplication
        // Keystore decrypt + snapshot parse happen in the lazy; do them off the main thread before the first frame.
        lifecycleScope.launch(Dispatchers.IO) { app.lks }
        setContent {
            val viewModel: ScheduleViewModel = viewModel(
                factory = ScheduleViewModel.Factory(
                    app.repository,
                    app.preferences,
                    app.studyPlanRepository,
                    app.updateChecker,
                    app.updatesDirectory,
                ),
            )
            val state by viewModel.state.collectAsStateWithLifecycle()
            // Every return to the app pulls a fresh schedule.
            LifecycleStartEffect(viewModel) {
                viewModel.refreshOnEntry()
                onStopOrDispose { }
            }
            // The schedule from phones nearby (beta): only while the app is open.
            val bleShare by app.preferences.bleShare.collectAsStateWithLifecycle(initialValue = false)
            LifecycleStartEffect(bleShare, state.selectedGroup) {
                val group = state.selectedGroup
                if (bleShare && group != null) app.bleExchange.start(lifecycleScope, group) { viewModel.refreshOnEntry() }
                onStopOrDispose { app.bleExchange.stop() }
            }
            LecturialTheme(
                appTheme = state.appTheme,
                customTheme = state.customThemes.firstOrNull { it.id == state.selectedCustomThemeId },
                darkTheme = state.darkTheme,
                builtInOverride = state.builtInThemeOverrides.firstOrNull {
                    it.theme == state.appTheme && it.isDark == state.darkTheme
                }?.palette,
            ) {
                LecturialApp(
                    state = state,
                    openPlanId = openPlanRequest?.planId,
                    openPlanRequestKey = openPlanRequest?.key ?: 0L,
                    openUpdatesKey = openUpdatesKey,
                    openOutlookKey = openOutlookKey,
                    openStudyKey = openStudyKey,
                    onOpenPlanConsumed = { key ->
                        if (openPlanRequest?.key == key) openPlanRequest = null
                    },
                    openLesson = openLessonRequest,
                    onOpenLessonConsumed = { key ->
                        if (openLessonRequest?.key == key) openLessonRequest = null
                    },
                    onGroupSelected = viewModel::selectGroup,
                    onTeacherSelected = viewModel::selectTeacher,
                    onSearchModeChanged = viewModel::setSearchMode,
                    tutorActions = remember(viewModel) {
                        TutorActions(
                            unlock = viewModel::unlockTutor,
                            openPicker = viewModel::setTutorSearch,
                            setGroups = viewModel::setTutorGroups,
                            selectGroup = viewModel::selectTutorGroup,
                        )
                    },
                    onGroupSearchQueryChanged = viewModel::setGroupSearchQuery,
                    onGroupsRetry = { viewModel.requestGroups() },
                    onLanguageTeacherSelected = viewModel::selectLanguageTeacher,
                    onDateSelected = viewModel::selectDate,
                    onMoveWeek = viewModel::moveWeek,
                    onToday = viewModel::goToToday,
                    onRefresh = viewModel::refresh,
                    onRetry = viewModel::retry,
                    onLectureStripeColorSelected = viewModel::setLectureStripeColor,
                    onPracticeStripeColorSelected = viewModel::setPracticeStripeColor,
                    onWidgetShowClassroomChanged = viewModel::setWidgetShowClassroom,
                    onWidgetShowTimeChanged = viewModel::setWidgetShowTime,
                    onWidgetShowStripeChanged = viewModel::setWidgetShowStripe,
                    onWidgetShowEndTimeChanged = viewModel::setWidgetShowEndTime,
                    onWidgetWrapTitleChanged = viewModel::setWidgetWrapTitle,
                    onWidgetOuterPaddingChanged = viewModel::setWidgetOuterPadding,
                    onWidgetHorizontalPaddingChanged = viewModel::setWidgetHorizontalPadding,
                    onWidgetVerticalPaddingChanged = viewModel::setWidgetVerticalPadding,
                    onWidgetItemSpacingChanged = viewModel::setWidgetItemSpacing,
                    onWidgetTitleTextSizeChanged = viewModel::setWidgetTitleTextSize,
                    onWidgetSecondaryTextSizeChanged = viewModel::setWidgetSecondaryTextSize,
                    onWidgetFontStyleChanged = viewModel::setWidgetFontStyle,
                    onWidgetLetterSpacingChanged = viewModel::setWidgetLetterSpacing,
                    onWidgetTitleMaxLinesChanged = viewModel::setWidgetTitleMaxLines,
                    onWidgetMatchAppChanged = viewModel::setWidgetMatchApp,
                    onWidgetBackgroundOpacityChanged = viewModel::setWidgetBackgroundOpacity,
                    onLessonAliasChanged = viewModel::setLessonAlias,
                    onAppThemeSelected = viewModel::setAppTheme,
                    onDarkThemeChanged = viewModel::setDarkTheme,
                    onBuiltInThemeSaved = viewModel::saveBuiltInThemeOverride,
                    onBuiltInThemeReset = viewModel::resetBuiltInThemeOverride,
                    onCustomThemeSelected = viewModel::selectCustomTheme,
                    onCustomThemeSaved = viewModel::saveCustomTheme,
                    onCustomThemeDeleted = viewModel::deleteCustomTheme,
                    onAppDisplayOptionsChanged = viewModel::setAppDisplayOptions,
                    onAppDisplayOptionsReset = viewModel::resetAppDisplayOptions,
                    onStudyPlanSaved = viewModel::saveStudyPlan,
                    onStudyPlanCompletedChanged = viewModel::setStudyPlanCompleted,
                    onStudyPlanDeleted = viewModel::deleteStudyPlan,
                    onDeadlineReminderDaysChanged = viewModel::setDeadlineReminderDays,
                    onLessonAlertsPause = viewModel::pauseLessonAlerts,
                    onScheduleWeeksBackChanged = viewModel::setScheduleWeeksBack,
                    onScheduleWeeksForwardChanged = viewModel::setScheduleWeeksForward,
                    onExtracurricularChoiceChanged = viewModel::setExtracurricularChoice,
                    onCheckForUpdates = viewModel::checkForUpdates,
                    onDownloadUpdate = viewModel::downloadUpdate,
                    onInstallUpdate = { update ->
                        requestUpdateInstallation(update, viewModel::reportInstallationError)
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavigationIntent(intent)
    }

    private fun handleNavigationIntent(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_OUTLOOK) {
            openPlanSequence += 1
            openOutlookKey = openPlanSequence
            intent.action = null
            return
        }
        if (intent?.action == ACTION_OPEN_STUDY) {
            openPlanSequence += 1
            openStudyKey = openPlanSequence
            intent.action = null
            return
        }
        if (intent?.action == ACTION_OPEN_UPDATES) {
            openPlanSequence += 1
            openUpdatesKey = openPlanSequence
            intent.action = null
            return
        }
        // A lesson tapped in the widget: open the schedule on it.
        val lessonId = intent?.getStringExtra(EXTRA_LESSON_ID)?.takeIf(String::isNotBlank)
        val lessonDate = intent?.getStringExtra(EXTRA_LESSON_DATE)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        if (lessonId != null && lessonDate != null) {
            openPlanSequence += 1
            openLessonRequest = OpenLessonRequest(openPlanSequence, lessonDate, lessonId)
            intent.removeExtra(EXTRA_LESSON_ID)
            intent.removeExtra(EXTRA_LESSON_DATE)
            return
        }
        val planId = intent?.getStringExtra(EXTRA_PLAN_ID)?.takeIf(String::isNotBlank) ?: return
        openPlanSequence += 1
        openPlanRequest = OpenPlanRequest(openPlanSequence, planId)
        intent.removeExtra(EXTRA_PLAN_ID)
    }

    override fun onStart() {
        super.onStart()
        // Fresh grades and notifications from the personal account, at most every half hour.
        // Off the main thread: the first lks access may still be constructing the repository.
        val app = application as LecturialApplication
        lifecycleScope.launch(Dispatchers.IO) { app.lks.refreshIfStale() }
        LessonAlerts.sync(this)
    }

    private fun requestUpdateInstallation(
        update: AppUpdateState.ReadyToInstall,
        onError: (AppUpdateState.ReadyToInstall, String) -> Unit,
    ) {
        pendingUpdate = update
        installationErrorHandler = onError
        if (packageManager.canRequestPackageInstalls()) {
            openPackageInstaller(update)
            return
        }
        runCatching {
            unknownSourcesSettings.launch(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:$packageName".toUri(),
                ),
            )
        }.onFailure {
            reportInstallationError(update, "Не удалось открыть разрешение на установку приложений")
        }
    }

    private fun openPackageInstaller(update: AppUpdateState.ReadyToInstall) {
        runCatching {
            val updatesDirectory = (application as LecturialApplication).updatesDirectory.canonicalFile
            val apk = File(update.apkPath).canonicalFile
            require(apk.isFile && apk.parentFile == updatesDirectory) { "APK-файл обновления недоступен" }
            // Debug builds have their own key and a .debug package, so no release APK is theirs.
            if (!BuildConfig.DEBUG && !isSameAppUpdate(this, apk)) {
                apk.delete()
                error("Файл обновления подписан не ключом Lecturial 2, установка отменена")
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }.onFailure { failure ->
            reportInstallationError(
                update,
                failure.message ?: "Не удалось открыть системный установщик",
            )
        }
    }

    private fun reportInstallationError(update: AppUpdateState.ReadyToInstall, message: String) {
        pendingUpdate = null
        installationErrorHandler?.invoke(update, message)
    }

    private data class OpenPlanRequest(val key: Long, val planId: String)

    companion object {
        const val EXTRA_PLAN_ID = "com.rassvet.lecturial.extra.PLAN_ID"
        const val EXTRA_LESSON_DATE = "com.rassvet.lecturial.extra.LESSON_DATE"
        const val EXTRA_LESSON_ID = "com.rassvet.lecturial.extra.LESSON_ID"
        private const val ACTION_OPEN_UPDATES = "com.rassvet.lecturial.action.OPEN_UPDATES"
        private const val ACTION_OPEN_STUDY = "com.rassvet.lecturial.action.OPEN_STUDY"

        /** Opens the Study tab, e.g. from a notification about new grades. */
        fun openStudyIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_STUDY)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        private const val ACTION_OPEN_OUTLOOK = "com.rassvet.lecturial.action.OPEN_OUTLOOK"

        /** Opens Settings → Outlook, e.g. after the Microsoft sign-in. */
        fun openOutlookIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_OUTLOOK)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** Opens Settings → About, where the update can be downloaded. */
        fun openUpdatesIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_UPDATES)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun openPlanIntent(context: Context, planId: String): Intent =
            Intent(context, MainActivity::class.java)
                .setAction("com.rassvet.lecturial.action.OPEN_PLAN")
                .putExtra(EXTRA_PLAN_ID, planId)
    }
}

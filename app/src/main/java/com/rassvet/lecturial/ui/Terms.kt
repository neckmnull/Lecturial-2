package com.rassvet.lecturial.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

/** The user agreement: accepted once in the first-run setup, and again whenever [VERSION] grows. */
internal object Terms {
    /** Bump when the text changes in substance: everyone is asked to accept it again. */
    const val VERSION = 2
    private const val PREFERENCES = "terms"
    private const val ACCEPTED = "accepted_version"

    fun accepted(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getInt(ACCEPTED, 0) >= VERSION

    fun accept(context: Context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit { putInt(ACCEPTED, VERSION) }
    }

    const val INTRO = "Lecturial 2 — бесплатное некоммерческое приложение, которое делают студенты в свободное время. " +
        "Это не официальное приложение Университета «Сириус» (НТУ): университет его не выпускает и за него не отвечает."

    /** Kept in step with docs/TERMS.md. */
    val sections = listOf(
        "Что это за приложение" to
            "Приложение бесплатное, без рекламы и платных функций. Исходный код открыт на GitHub. " +
            "Пользоваться им можно только в личных учебных целях.",
        "Расписание может ошибаться" to
            "Расписание берётся с публичного сайта schedule.siriusuniversity.ru и из общего кэша Lecturial. " +
            "Оно может отставать от сайта или содержать ошибки. Экзамены, переносы и всё важное сверяйте " +
            "с официальными источниками университета. Авторы не отвечают за пропущенные занятия и другие последствия.",
        "Ваши данные" to
            "Группа, настройки, планы и данные личного кабинета хранятся на телефоне. В общий кэш расписания " +
            "(Supabase) уходят только название группы, даты недели и случайный номер установки, без имени и " +
            "местоположения. Пароль от личного кабинета вводится только на сайте университета. Навигатор определяет " +
            "местоположение на телефоне; карта здания выдаётся только после проверки входа в личный кабинет, " +
            "для этого при загрузке карты cookie сессии передаются функции Lecturial и не хранятся. " +
            "Только с отдельного согласия навигатор может отправлять уровни Wi-Fi в местах здания без имени, номера телефона и времени; это можно выключить в настройках. " +
            "Только со вторым, тоже отдельным согласием и разрешением на местоположение «Разрешить всегда» телефон во время пары в корпусе " +
            "делает в фоне до двух сканов Wi-Fi за пару и привязывает их к аудитории пары по расписанию; отправляется так же, без имени, " +
            "номера телефона и времени, и тоже выключается в настройках. " +
            "Подробно — в разделе «Конфиденциальность» в настройках. " +
            "Принимая соглашение, вы соглашаетесь на такую обработку.",
        "Учётные записи" to
            "Входя в личный кабинет, вы пользуетесь своей учётной записью университета и соблюдаете его правила. " +
            "Не передавайте доступ другим людям.",
        "Без гарантий" to
            "Приложение предоставляется «как есть» и может работать с перебоями. Функции с пометкой «бета» " +
            "(навигатор по зданию, расписание по Bluetooth) экспериментальные. Навигатор — подсказка, " +
            "а не точная навигация: в здании ориентируйтесь и по указателям.",
        "Обновления" to
            "Обновления приходят с GitHub. Некоторые из них обязательные — для безопасности и совместимости. " +
            "Если соглашение изменится, приложение попросит принять его снова.",
        "Как отказаться" to
            "Если вы не согласны, не пользуйтесь приложением. Удаление приложения стирает все его данные " +
            "на телефоне; запись в общем кэше с вами не связана. Вопросы и ошибки — в Telegram-канале " +
            "@lecturial_2 или на GitHub.",
    )
}

@Composable
private fun TermsSections() {
    Text(Terms.INTRO, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    Terms.sections.forEach { (title, text) -> PrivacySection(title, text) }
}

/** The agreement with an «accept» checkbox; [onAccepted] runs once it is accepted. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TermsAcceptPage(context: Context, title: String, onAccepted: () -> Unit, modifier: Modifier = Modifier) {
    var agreed by rememberSaveable { mutableStateOf(Terms.accepted(context)) }
    Column(modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            TermsSections()
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp)
                .toggleable(value = agreed, role = Role.Checkbox, onValueChange = { agreed = it }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = agreed, onCheckedChange = null)
            Text("Я прочитал(а) соглашение и принимаю его", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp))
        }
        Button(
            onClick = { Terms.accept(context); onAccepted() },
            enabled = agreed,
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp).height(ButtonDefaults.MediumContainerHeight),
            contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
        ) { Text("Принять и продолжить") }
    }
}

/** For people who set the app up before the agreement existed, or before its current version. */
@Composable
internal fun TermsGate(context: Context, onAccepted: () -> Unit) {
    TermsAcceptPage(
        context = context,
        title = "Пользовательское соглашение",
        onAccepted = onAccepted,
        modifier = Modifier.statusBarsPadding().navigationBarsPadding(),
    )
}

/** Read-only, from Settings → About. */
@Composable
internal fun TermsScreen(modifier: Modifier = Modifier, onBack: () -> Unit) {
    SettingsPage(title = "Соглашение", onBack = onBack, modifier = modifier, spacing = 16.dp) {
        TermsSections()
    }
}

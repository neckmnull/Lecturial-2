# Lecturial 2 design

## Direction

The interface follows Material 3 Expressive while remaining calm and minimal. Screen backgrounds use large, soft Material You tonal fields derived from the active color scheme; they contain no lines, grain, or motion. Blue and gold accents are used selectively for weekdays, active navigation, and lesson types. Large shadows, brightly colored cards, and decorative panels are avoided.

## Palette

- Primary background: `#000000`.
- Primary text: `#F4F4F5`.
- Secondary text: `#9A9AA3`.
- Day and selected-tab accent: `primaryFixed` `#B7C7FF`, container `#27407A`.
- Lecture container: `#16506C`.
- Practice container: `#6B4C00`.
- App typeface: Manrope. The widget keeps the system typeface.
- App surfaces follow the Material 3 tonal hierarchy: the background sits below `surfaceContainer*`, with `primaryContainer` reserved for selected and emphasized states.

The palette does not depend on device dynamic color. Red is reserved for errors and the offline banner. Ocean, Forest, and Sunset provide distinct backgrounds, surfaces, containers, and borders while preserving the same hierarchy and contrast goals.

## Main schedule screen

- The header contains the study group and a compact summary of today’s class count.
- Days appear in a vertical feed, with the current day explicitly identified.
- A next-week divider and date range follows the remaining days of the current week.
- Each lesson shows type and current-state chips, time on the left, and the subject on its own line. The current or nearest class receives a left accent stripe.
- Instructor names are shortened for compact display.
- The default campus service label is hidden because it is not an address.
- A rest hint appears between lessons when the gap is meaningful.
- Bottom navigation contains Schedule, Plans, and Settings, with the selected tab using `primaryContainer`.
- The schedule feed is prepared in advance and avoids stretch overscroll to keep rapid scrolling responsive.
- All states must remain understandable with large system fonts and TalkBack.
- App motion follows `MotionScheme.expressive()` without interfering with scrolling.

## Components and motion rules

- Touch targets are at least 48 × 48 dp; small visuals (a 30 dp check circle) use `minimumInteractiveComponentSize()`.
- A setting with a switch is one row: `WidgetSettingSwitch` makes the whole row `toggleable` with `Role.Switch`; the `Switch` itself has `onCheckedChange = null`. Checkboxes and radio buttons in rows work the same way.
- Custom clickable rows and cards declare a `role` (and an `onClickLabel` when the action isn't obvious); single-choice cards announce `Role.RadioButton` and `selected`.
- Dialogs have at most two actions: dismiss on the left, confirm on the right. Extra actions (sign out, add) go into the dialog content.
- Deleting something that has no undo (a plan) asks once in a dialog with a red «Удалить».
- Forms with more than a couple of fields (the plan editor, the curator's pair) are M3 full-screen dialogs (`FullScreenFormDialog`): a cross on the left, «Сохранить» as a text button on the right. A tap outside never closes them; closing a changed form asks «Не сохранять изменения?». Their fields use `rememberSaveable`, so a theme, font size or language change keeps the input.
- Gestures always have a visible or spoken alternative: tab swipes have the navigation bar, week swipes have arrows, pull-to-refresh is a TalkBack action «Обновить расписание».
- Navigation follows the window width: a bottom navigation bar below 600 dp, a navigation rail from 600 dp (tablets, landscape). There are at most five destinations — «Учёба» (students) and «Статистика» (staff) never show together. Screen content and forms stay within `ReadableContentWidth` (640 dp, about 75 characters) and are centred.
- Text on a coloured role (`onPrimary` and the like) is near-black or white, whichever has the higher WCAG contrast.
- A progress indicator that replaces content has a `contentDescription`.
- Animations take their specs from `MaterialTheme.motionScheme` (`fast`/`default`/`slow` × `Spatial`/`Effects`): spatial specs for size, position and rotation, effects specs for fades and colour. Raw `tween` is kept only for the schedule's fade-through jump (M3 emphasized easing) and the optional line-pattern wallpaper, which draws its lines at a user-set speed. Expanding sections use `expandVertically + fadeIn` and `shrinkVertically + fadeOut`.
- Corner radii come from `MaterialTheme.shapes` (the M3 scale 4/8/12/16/28 dp) or `CircleShape`; user-set tile radii are the only exception.

## Today widget

- Compact 2×2 default size with resizing support.
- No outer stroke; surface color separates the widget from the launcher.
- Material 3 Expressive styling uses a 24 dp outer radius and 16 dp lesson-container radii.
- Android 12+ uses system Material You accent colors; older versions use a Material 3 purple fallback palette.
- Lesson rows do not use colored backgrounds. A thin left stripe distinguishes lecture and practice colors.
- The widget displays a compact date header, lesson and plan counters, the nearest active plan, and a vertically scrollable lesson list.
- The fixed background is `#303030` and primary text is `#C6C6C6`; accent colors are limited to side stripes.
- A row contains the complete time range, subject, and classroom; the campus label is omitted.
- Rows are not individually clickable and have no pressed highlight because vertical gestures are reserved for scrolling.
- Widget options live on a dedicated app screen and include stripe colors, classroom visibility, end-time visibility, title wrapping, text sizes, and spacing.
- Subject names may occupy up to two lines while preserving comfortable scrolling.
- Default text is 12 sp for the subject and 11 sp (Material's smallest label size) for time, classroom and the header; smaller sizes are only the user's own choice in the widget settings.
- When data is unavailable, the widget asks the user to open the app and refresh the schedule.
- Tapping outside the collection opens Lecturial 2.

## Plans

- Goals, tasks, and deadlines are stored only in the local Room database.
- The Plans tab shows active, due-today, and completed filters plus active/today/overdue counters.
- Every plan can have an optional note and due date, and can be edited, completed, restored, or deleted offline.
# Publishing Lecturial 2

## Repository package

The source tree includes Gradle Wrapper, README, architecture and design documentation, contribution guidelines, GitHub templates, the project license (all rights reserved), and the third-party licenses in `licenses/`.

## Before public distribution

1. Verify the right to redistribute `onboarding_sirius_logo.png`. No evidence of permission is bundled with this repository; obtain permission or replace it with original artwork. See [third-party notices](THIRD_PARTY_NOTICES.md).
2. The project is all rights reserved (see `LICENSE`): copying or distributing the code needs the author's permission. Versions published before 14 December 2026 stay under Apache License 2.0.
3. Make sure you own or have permission to distribute all submitted code. The attribution notice uses the neutral name `Lecturial 2 contributors`; update README and NOTICE if a specific person or organization should be named.
4. Review staged files before every release. `.gitignore` does not remove secrets that have already been tracked.

## Creating the repository

Recommended repository name: `Lecturial-2`.

Recommended description: `Неофициальное Android-приложение Университета «Сириус»: расписание без интернета, оценки и посещаемость из личного кабинета, план дня и виджет.` Set the website to the latest release and upload `artwork/social-preview.png` under Settings → Social preview.

Recommended topics: `android`, `kotlin`, `jetpack-compose`, `material3`, `schedule`, `room`, `datastore`, `android-widget`.

Create an empty repository without generated README, `.gitignore`, or license files because they are already included. Keep it private until all third-party material has been reviewed.

```powershell
git init -b main
git add .
git status --short
git diff --cached --stat
git diff --cached --name-only
```

Before committing, verify that `keystore/`, `keystore.properties`, `local.properties`, `.gradle/`, `.kotlin/`, build outputs, and `publication/` are absent. `keystore.properties.example` should remain because it contains no real credentials.

```powershell
git commit -m "Initial public source release"
git remote add origin https://github.com/YOUR_ACCOUNT/Lecturial-2.git
git push -u origin main
```

For an existing Git repository, retain its current configuration and branches. On Linux/macOS, preserve the executable bit with `git update-index --chmod=+x gradlew`.

## Publishing an app release

The distributable Lecturial 2 package ID is `com.rassvet.lecturial2`. It is intentionally
different from the Lecturial 1 ID `com.rassvet.lecturial`, so Android and Google Play can
install both applications on the same device even when they use different signing keys.
Do not change the Lecturial 2 package ID again after its first store publication.

1. Update `versionCode` and `versionName` in `app/build.gradle.kts` and the version shown in README.
2. Run the relevant checks and build APK/AAB artifacts with the long-term release key. Verify an in-place upgrade over the previous release without deleting app data.
   `:app:assembleRelease` автоматически запускает `checkReleaseApk`: подпись v2/v3 одним release-сертификатом,
   отсутствие данных здания, секретов и файлов подписи, безопасные флаги манифеста и разрешённые компоненты.
   Ошибка проверки останавливает сборку. Нужны Python 3 и `apksigner` в последней установленной версии
   build-tools из `ANDROID_HOME` или `ANDROID_SDK_ROOT`; путь к Python можно задать через `-Ppython=`.
   Сборку запускайте с `--no-configuration-cache`. При первом запуске проверьте библиотечные записи
   итогового манифеста; новые разрешения и экспортируемые компоненты добавляйте в allowlist только после проверки.
3. Create a version tag such as `v1.4.4` only after confirming the corresponding build.
4. Create a GitHub Release with English notes and attach exactly one signed `.apk` for direct installation. Use a descriptive name such as `Lecturial-2-v1.6.1.apk`. The updater selects the first trusted `.apk` asset returned by GitHub, so multiple APK assets make selection ambiguous. AAB files are intended for stores, not direct installation.
5. Never attach the keystore, passwords, or local configuration. Review transitive dependency licenses before binary distribution.
6. Back up the release key securely. Future updates with the same application ID must use the same key.
7. Publish a stable, non-draft GitHub Release. The in-app updater reads the repository's
   `releases/latest` endpoint, accepts only an `.apk` asset hosted under this repository's
   `releases/download/` path, and downloads it into the app's private cache. Android then
   opens the system package installer through `FileProvider`; the user must confirm the
   update. On Android 8+ the first update may also require enabling **Install unknown apps**
   for Lecturial 2. Silent installation is intentionally unsupported.
8. Install the previous release on a physical device, use the update card in
   **Settings → About**, and verify that app data remains intact. Also test denial and later
   approval of the unknown-apps permission.

The full updater contract, state model, security boundaries, and troubleshooting guide are in
[UPDATER.md](UPDATER.md). Build commands are listed in [CONTRIBUTING.md](../CONTRIBUTING.md). Preparing
the repository does not by itself verify UI behavior, notifications, widgets, or installation on
a physical device.

## Проверка зависимостей

`gradle/verification-metadata.xml` закрепляет SHA-256 зависимостей и плагинов, включая метаданные:
это защищает от подмены файла в репозитории или кэше. Исключены только IDE-загрузки `*-sources.jar`
и `*-javadoc.jar`. Пока `<components/>` пуст, обычная сборка не пройдёт проверку зависимостей.
Перед первой сборкой сопровождающий генерирует суммы из доверенных загрузок:

```bash
./gradlew --write-verification-metadata sha256 :app:assembleRelease :app:testDebugUnitTest :navigator:testDebugUnitTest :app:lintDebug :app:lintRelease
```

После изменения версии зависимости заново выполните эту команду, прочитайте diff
`gradle/verification-metadata.xml` и закоммитьте его вместе с изменением версии.
При запуске добавьте `--no-configuration-cache`, как и при обычной сборке release.
Генерация фиксирует полученные файлы, поэтому сама по себе не доказывает, что они безопасны.

Проверку APK можно запустить отдельно:

```bash
python -I tools/check_release_apk.py path/to/release.apk --apksigner path/to/apksigner --manifest path/to/merged/AndroidManifest.xml
```

Gradle передаёт итоговый текстовый манифест release через AGP Artifacts API. Без `--manifest`
ручной запуск пишет `manifest: not checked`; бинарный манифест из APK не разбирается.
Тесты без Android SDK: `python -I tools/test_check_release_apk.py`.

## Required updates

A release can make older versions update before they can be used again. Add a hidden line to
the release notes on GitHub:

```html
<!-- lecturial-min-version: 1.13.0 -->
```

Installed versions older than that show only an update screen with a download button, on the
next start (the app checks about every four hours) or from the update notification. Keep the
line in later releases while the requirement matters: the app reads the latest release only.
Without the line, updates stay optional. The app counts the marker only when a `-->` (or the end
of the notes) follows the version, and ignores a minimum version above the release's own version,
so mentioning the marker in prose or a typo in the number cannot lock users out.

## Calendar sync setup

Google Calendar sync needs no setup: the app writes events through Android's calendar provider
into a calendar the user picks, and the phone's Google account sync takes them on to Google
Calendar. It only asks for the calendar permission.

Outlook sync signs in with the app registration whose client ID is set as
`lecturial.msClientId` in `gradle.properties`; an empty value turns the sync off. A fork
registers its own app in Microsoft Entra ID as a public client for any organisation and
personal Microsoft accounts, with the redirect URIs `<applicationId>://oauth` and the delegated
Microsoft Graph permission `Calendars.ReadWrite`. Work and school accounts may need their
administrator's approval until the publisher is verified.

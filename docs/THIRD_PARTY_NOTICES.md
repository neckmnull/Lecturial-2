# Third-party notices

Original Lecturial 2 code and documentation are all rights reserved (see [LICENSE](../LICENSE)). Third-party materials retain their respective terms.

## Manrope

Files matching `app/src/main/res/font/manrope_*.ttf` contain the Manrope typeface.

- Copyright: Copyright 2018 The Manrope Project Authors.
- Source: https://github.com/googlefonts/manrope.
- License: SIL Open Font License 1.1.
- Full text: [licenses/Manrope-OFL.txt](../licenses/Manrope-OFL.txt).

## НТУ Навигатор (navigator module)

The `navigator/` module is НТУ Навигатор (GmcNavi), an indoor navigator of the НТУ «Сириус» main building, included with its author's permission. Its floor plans, Wi-Fi radio map and room data (`navigator/src/main/assets/`) come from that project. In Lecturial it speaks through Android speech synthesis; the recorded voice of the standalone app is not included.

## Material Symbols

The navigator's maneuver, connector and control icons (`navigator/src/main/res/drawable/ya_*.xml` marked «Material Symbols») are Material Symbols by Google.

- Source: https://github.com/google/material-design-icons.
- License: Apache License 2.0.
- Full text: [licenses/Apache-2.0.txt](../licenses/Apache-2.0.txt).

## Sirius names, logo, and schedule data

The project contains `app/src/main/res/drawable-nodpi/onboarding_sirius_logo.png` and the supporting file `artwork/render-onboarding-logo.html`. This source package does not include evidence of permission to redistribute the logo. Obtain permission from its owner or replace it with original artwork before public distribution, and update related references. The project license grants no rights to this logo.

Schedule data is loaded from https://schedule.siriusuniversity.ru/. The project license does not relicense website data and does not imply that the university officially supports this project.

## Build dependencies

AndroidX, Compose, Room, DataStore, Kotlin, kotlinx, OkHttp, and build tools are resolved through Gradle. Versions are listed in `app/build.gradle.kts` and `build.gradle.kts`; each dependency remains subject to its owner’s terms. Gradle Wrapper files live in `gradle/wrapper/`; Gradle uses Apache License 2.0: https://github.com/gradle/gradle/blob/master/LICENSE.

This document identifies bundled material and major dependency groups. It is not a substitute for a complete transitive-license report when distributing APK or AAB artifacts.
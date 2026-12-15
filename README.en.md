<div align="center">
  <img src="./artwork/readme-header.svg" width="100%" alt="Lecturial 2" />

**An unofficial Android schedule app for Sirius University.**<br />
It works offline, shows grades from the student account and fits homework into your free time.

<a href="https://github.com/neckmnull/Lecturial-2/releases/download/v1.15.3/Lecturial-2-v1.15.3.apk"><img src="https://img.shields.io/badge/Download_APK-v1.15.3-345EBC?style=for-the-badge&amp;logo=android&amp;logoColor=11141A&amp;labelColor=EEF1F7" alt="Download Lecturial 2 v1.15.3" /></a>
<a href="https://t.me/lecturial_2"><img src="https://img.shields.io/badge/Telegram_channel-11141A?style=for-the-badge&amp;logo=telegram&amp;logoColor=8AABFF" alt="Telegram channel @lecturial_2" /></a>

<sub><a href="./README.md">Русская версия</a></sub>

</div>

<p align="center">
  <img src="./artwork/demo.gif" width="300" alt="Short clip: the current class in the feed, swiping by day, grades and the day plan" />
</p>

<details>
<summary><b>Screenshots</b></summary>
<br />
<p align="center">
<img src="./artwork/screenshots/1-schedule.png" width="48%" alt="Schedule as a feed with the current class" /> <img src="./artwork/screenshots/2-by-day.png" width="48%" alt="Schedule by day with a week strip" />
</p>
<p align="center">
<img src="./artwork/screenshots/3-study.png" width="48%" alt="Study tab with grades and attendance" /> <img src="./artwork/screenshots/4-day-plan.png" width="48%" alt="Day planner with lessons, homework and free time" />
</p>
</details>

<p align="center"><sub>The group, teachers and grades in the clip and screenshots are made up. The app itself is in Russian.</sub></p>

## Features

- **Schedule** as a feed or a day at a time: the current class, time left, gaps between classes. Tutor hours and other events stay out of the way.
- **Student account.** Grades and absences on the lesson cards; a Study tab with attendance, homework, exams and credits, notifications and news. New grades arrive as notifications.
- **Day planner.** Homework, deadlines and getting ready for tomorrow fitted into the free time, re-planned as you tick things off.
- **Offline.** Loaded weeks stay on the phone.
- **Today widget**, reminders before a class and a notification for the current one.
- **Calendars.** Lessons and plans in Google Calendar or Outlook.
- **Statistics.** Free rooms, group and teacher load, shared gaps.
- **Tutor mode.** Multiple groups, group analytics and schedule-change notifications, unlocked with a personal code.
- **Indoor navigator (beta).** A dedicated tab with the NTU map, room search and routes from lesson cards. Enable it in **Settings → Beta features** on Android 10+.
- **Looks.** Material You, 16 themes, custom palettes and live wallpapers.

## Install

Download [`Lecturial-2-v1.15.3.apk`](https://github.com/neckmnull/Lecturial-2/releases/download/v1.15.3/Lecturial-2-v1.15.3.apk), allow installs from your browser if Android asks, and open it. Installed versions update from **Settings → About → Updates**.
The SHA-256 of every release is in the [Russian README](./README.md#установка) and the release notes. Android 8.0 or newer.

Lecturial 2 is a non-commercial experiment, made for free to help a friend. It is not an official app and is made without any cooperation with, or affiliation to, Sirius University or the Sirius NTU. It reads the university's schedule website, so a change there can break loading until the next update.

## Developers

Kotlin, Jetpack Compose and Material 3, Room, DataStore, OkHttp. Build with `./gradlew assembleDebug`; checks, requirements and the toolchain are in [CONTRIBUTING.md](./CONTRIBUTING.md), the design in [ARCHITECTURE.md](./docs/ARCHITECTURE.md) and [DESIGN.md](./docs/DESIGN.md), releases and the in-app updater in [PUBLISHING.md](./docs/PUBLISHING.md) and [UPDATER.md](./docs/UPDATER.md). In Russian: the [user guide](./docs/USER_GUIDE.md), the [developer guide](./docs/DEVELOPER_GUIDE.md) and the [security overview](./docs/SECURITY.md).

All rights reserved: copying the code needs the author's permission, see [LICENSE](./LICENSE); Manrope under SIL OFL 1.1; third-party material in [THIRD_PARTY_NOTICES.md](./docs/THIRD_PARTY_NOTICES.md).

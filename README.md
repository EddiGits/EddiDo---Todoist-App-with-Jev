# EddiDo: a Todoist-style Android app with natural-language tasks

Type a task in plain words and EddiDo works out the rest:

| You type | You get |
|---|---|
| `call mom tomorrow 7pm` | "Call mom", tomorrow 7:00 PM, notification |
| `wake me up every weekday 6am` | "Wake up", ringing alarm Mon–Fri at 6:00 |
| `10 min timer` | Ringing alarm in 10 minutes |
| `pay rent on 5th p1 #finance @home` | P1, Finance project, label `home`, due on the 5th |
| `gym every mon, wed and fri 6:30am` | Repeats on those days |
| `buy milk, eggs and bread` | The AI files it under Shopping and adds the `groceries` label |

The AI side is inspired by [Shapeshift](https://github.com/anishfn/shapeshift). Here the AI decides as much as it can, including dates, and the code keeps an offline copy of each rule as a backup.

- `ai/`: Jev picks the tab, project, labels, priority and reminder as you type.
- `parse/`: code reads dates, times, repeats, durations and list items, in English, Tamil or Hindi.
- `alarm/` rings exact alarms (`setAlarmClock`, shown full screen over the lock screen), or brings up a pop-up or a notification, with Done and Snooze buttons. It re-arms repeating tasks and restores alarms after a reboot.

## One list with Eddi Station and Claude

Tasks can live in the owner's own Cloudflare account: a small Worker with the list, which the home screen app Eddi Station and Claude use too. EddiDo keeps every task on the phone as well, works without a connection, and sends what changed as soon as there is one.

- `cloud/SharedList.kt` turns a change into small steps ("this title", "these labels"), so two sides that change different things don't undo each other. An open task is never dropped: one that was edited here while someone else removed it goes back on the list.
- `cloud/Cloud.kt` connects, sends, takes over the answer, and sends pop-ups. Firebase only says "the list has changed".
- `cloud/EddiStation.kt` sees to it that one item comes up once. Eddi Station asks EddiDo before it brings up anything; a version too old to ask keeps the plain reminders, and EddiDo rings only the alarms.
- `alarm/PopActivity.kt` is the reminder as a pop-up over any app, with 10 min, 1 hour and Done.

Connect it under Browse > Settings. Habits, timers, lists, countdowns and notes stay on the phone.

The sign-in code and the Jev and OpenRouter keys are typed in the app, sealed with a key from Android's key store, and left out of backups. No key is in this code or in the APK.

## Tabs and the creator

Eight tabs, each with its own list you can edit: **Tasks** (Today / Upcoming / Inbox / Browse), **Timer**, **Stopwatch**, **Focus** (pomodoro), **Habits** (streaks), **Lists**, **Countdown** and **Notes**.

Tap **+** and the creator grows out of the button in a circle. Type at the bottom. When you pause, Jev picks the tab: the highlight slides there and the preview above changes into what you're making, for example a timer ring filling to 10:00 or list items dropping in one by one. Tab switching works like Shapeshift's: below 40% confidence nothing changes; 40–70% the highlight is dashed; 70%+ it commits; and a different tab must win twice in a row (or be 85%+ sure) to take over. Tap an icon yourself and it stays until you change the text a lot. Nothing is created until you press the accept button.

Animations use Shapeshift's spring values (`ui/motion/Motion.kt`), turned down to quick fades when the phone's "Remove animations" setting is on. `phone/PhoneTest.kt` runs the app without a phone and puts pictures of its screens in `app/build/preview`.

## Who decides what

As in Shapeshift: **Jev decides, code computes.** One Jev call per typing pause (~0.4–0.8 s, 20–40 questions answered together). Following Shapeshift's rule ("never ask Jev to extract values or do date math"), Jev is never asked *what date*. It's asked *which kind of day*, and code works out the date (`data/JevReader.kt`):

| Jev chooses | Code computes |
|---|---|
| Which tab (task, timer, habit…) | — |
| Which day: today / tomorrow / day after / a weekday / this weekend / next week / written date / festival | The actual date; festivals from a date table (`parse/Festivals.kt`) |
| Part of day and am/pm | The time, from the digits in the text ("dinner at 8" → 8 PM) |
| Repeat: none / daily / weekdays / weekly / monthly / yearly / hourly | The repeat rule and its interval ("every 2 hours") |
| Unit of a length of time (so "10 nimisham" works) | Seconds |
| For each word: "is this only about when / how / reminding?" | The title: the remaining words |
| Project, priority, labels, reminder, alarm vs notification | — |

The parser (`parse/QuickAddParser.kt`) fills the chips instantly before Jev answers and works offline. Chips you pick yourself always win. `data/TaskResolver.kt` holds the rules for both the live chips and the saved task. Live tests of the real API: `JEV_KEY=… ./gradlew testDebugUnitTest --tests '*JevLiveTest*'`.

**When Jev asks for help:** the same Jev call also decides whether a chat model is needed. That happens only for dates Jev can't choose from its options: a festival not in the table (Ganesh Chaturthi, Good Friday, Ramzan, Christmas Eve), or a rule or personal knowledge (last Friday of the month, two days after Pongal, full moon, my birthday). It routed 31/31 test phrases correctly. Only then, and only after you stop typing, one call goes to OpenRouter (`deepseek/deepseek-v4.1-flash`, thinking off, ~2 s, ~$0.0002). That call is told what Jev already decided and fills in just the title and timing. Jev's own answers (tab, project, reminder, whether it repeats) and anything you typed explicitly still stand. Everyday phrases never reach it. With no OpenRouter key, the app runs on Jev alone.

Live tests of both APIs: `JEV_KEY=… OPENROUTER_KEY=… ./gradlew testDebugUnitTest --tests '*LiveTest*'`.

## Build

1. `./gradlew testDebugUnitTest`, then `./gradlew assembleRelease` (JDK 17 or 21, and an Android SDK with platform 36 and build tools 36.0.0).
2. The APK is `app/build/outputs/apk/release/app-release.apk`. It is signed with the machine's own `debug.keystore`, or with the key named in `secrets.properties` (see `secrets.properties.example`).
3. To hear of changes at once, put the Firebase project's `google-services.json` for `com.edwin.eddido` in `app/` before the build. It is git-ignored.

**Keep the keystore safe.** Android only installs an update over the app if it is signed with the same key. Versions up to 2.3.0 had the package `com.eddigits.eddido` and another key; 3.0.0 is an app of its own and installs beside them.

# Handoff for a new Claude chat — my two apps: uptime and LAN Share

I'm continuing in a new Claude chat because the old one got too long. My Claude memory carries
over; this file adds the project details memory doesn't keep. Both apps were built in that one
chat: **LAN Share** first (sections 11–14), then **uptime** (sections 1–10).
The same file is in both repos at `docs/handoff.md`.
Last updated: 19 Nov 2026.

---

## 1. Who I am and how I want to work

- I'm **Chinna** (data engineer at Lands' End). **uptime** is my personal Android app, for my own phones only. It won't be published.
- **Don't waste tokens or CI.**
  - Run tests locally first, then run CI **once**.
  - Write proper test cases and check them carefully.
  - Don't iterate through many CI reruns.
- **No screenshot proof.** Validate with tests.
- **Installing cleanly matters most.** No Play Protect or antivirus blocks. I'd rather drop a feature than risk the app being blocked.
- **Discuss and finalize before big changes.** Go element by element: agree on the behaviour, write it into `docs/spec.md`, then build. I felt I wasted time and tokens "vibecoding" earlier.
- When I say "test only this change", test only that.
- Be honest with me, not blindly supportive.
- **Security:**
  - Never ask me to paste passwords, tokens or keys in chat.
  - Secrets go only into GitHub settings, which I add myself.
  - My Claude API key is pasted by me into the app's Settings on the phone. It's stored encrypted (Android Keystore), never in code, the APK, GitHub or chat.
  - I set a monthly spend limit in the Anthropic console.
  - My email is for identification only. Never share it externally.
- **Commits:** author `Chinna <NikhilChinna9579@users.noreply.github.com>`, with these trailer lines:
  ```
  Co-Authored-By: Claude <noreply@anthropic.com>
  ```

## 2. My phones (the app must work on both)

1. **Google Pixel 7 Pro** (modern Android).
2. **Vivo with FunTouch OS, Android 8.1.0.** The app must support it (minSdk 26). It has the Jovi assistant, which also tracks steps.

Old Android needs extra care: older SQLite (3.18–3.22), older APIs, and keyboard/focus quirks.

## 3. Repo and build

- **GitHub:** `NikhilChinna9579/life.log` (private; the repo keeps its old name). Branch `main`.
- **Package:** `com.nikhil.lifelog`. Kept so updates install over the old app and data is preserved.
- **App name:** **uptime** (renamed from life.log on 19 Nov 2026).
- **Stack:**
  - Kotlin + Jetpack Compose, minSdk 26, targetSdk 35.
  - SQLite through a `Store` class (DB version 8, which added the `task_days` table).
  - Robolectric 4.14.1 for tests.
- **Key docs in the repo:**
  - `docs/spec.md`: the agreed behaviour of every part of the app. Every line has a test, and a behaviour change starts there.
  - `docs/architecture.md`
  - `README.md`
- **CI:** `.github/workflows/build.yml` ("build and check").
  - It runs only by hand (workflow_dispatch). It fetches the on-phone Whisper speech model, builds, and runs the unit tests.
  - It publishes **`uptime.apk`** to the GitHub release tagged `latest`.
  - An optional emulator screenshot run exists, off by default; I don't want it.
  - Start: `gh workflow run build.yml --ref main`
  - Download the APK: `gh api repos/NikhilChinna9579/life.log/releases/tags/latest` → the asset named `uptime.apk`.
- **Local build** (needs JDK 17, Android SDK 35, Gradle 8.14.3; a new workspace must set these up first):
  ```
  cd android && gradle --offline --no-daemon -PnoOldAndroid testDebugUnitTest assembleDebug
  ```
  - `-PnoOldAndroid` skips `OldAndroidTest` (runs on SDK 26–28). That test needs Robolectric jars that only CI downloads.
  - To check it locally, copy it to a temporary test class at sdk 34. Only `firstOpenAsksOnlyForWhatExistsHere` is expected to fail there. Delete the copy afterwards.
  - Read the results from `app/build/test-results/testDebugUnitTest/*.xml`.
- **API-level check:** a small script scans the compiled classes against `api-versions.xml` for calls above API 26. Every call it finds must be guarded. Currently the guarded ones are: RemoteCollectionItems (31), getCurrentLocation (30), getMainExecutor (28), canScheduleExactAlarms.
- **Status at handoff:**
  - Last commit: `47c0599`.
  - **1,056 tests pass**, CI is green, and the latest `uptime.apk` was delivered.

## 4. Code map (`android/app/src/main/java/com/nikhil/lifelog/`)

- **brain/**: Claude API use.
  - `Brain`: fallback understanding of log lines and photos, a history of the last AI calls, greetings.
  - `Ask`: answers questions from the whole database.
    - `Ask.local` handles common questions without the API.
    - Otherwise Claude gets a `query` tool (read-only SELECT) and `SCHEMA`.
  - `Prompt`, `Snapshot`, `Wire`.
- **capture/**: `Voice` (on-phone Whisper speech recognition) and `Photo` (camera/gallery; the camera falls back to the gallery if it can't get a file).
- **data/**:
  - `Store`: the SQLite database with all reads and writes.
    - Its `onChanged`, `onEntryAdded` and `onUnresolved` hooks are wired up in `Data`.
    - `once()` stops a double tap from saving twice within 2 seconds.
  - `Data`: settings, the store singleton and its hooks. On every change it calls `Goals.check`.
  - `Demo`: sample data for screenshots.
- **logic/**:
  - `Agenda`: when tasks are scheduled, missed, next or overdue. Statuses are DONE, LATE and SKIPPED. Repeats: ONCE, HOURLY, DAILY, WEEKDAYS, WEEKENDS, WEEKLY, MONTHLY, YEARLY.
  - `Parse`, `Plan` (with `kindPicked`), `Changes` (includes AddLine and RemoveLine).
  - `ListWords`: understands phrasings for the Purchase list and Learnings.
  - `Repair` + `Protect`: the typo fixer. Protect is a list of about 3,500 real words it must never change, so "socks" no longer becomes "rock".
  - `Move` / `StepMath`: step counting with plausibility rules.
  - `Schedule`, `Buddy` (Tiko's random seeded days), `Catalog` (tip of the day), `Activity`, `Words`, `Understand`, `Search`, `Sky`, `Geo`, `Relate`, `Picture`, `StepDetect`.
- **system/**:
  - `Reminders`: channel `task_reminders`.
    - Includes a test reminder and a list of problems that stop reminders.
    - Skips days already done.
    - The notification's DONE action calls `completeTask`.
  - `Steps`:
    - One shared listener on the step-counter chip.
    - Background reads every 30 minutes, plus an exact read at 23:58.
  - `StepService`: motion only, minimal notification.
  - `Brief`: the morning brief lists only today's tasks.
  - `Goals`: notifications for step goal reached, all exercise goals done, and streak milestones; each at most once a day.
  - `ListWidgets`: the Now, Grocery and Steps widgets.
  - `Widget`: the voice Ask/Log widget.
  - `Here`: location for log lines.
  - `Backup`, `WeatherNow`, `VoiceTile`.
  - `Crash`: keeps the last error. Settings shows it with Copy and Clear.
- **ui/**: one file per page: `TodayScreen`, `MoveScreen`, `NotesScreen` (Now, Backlog, list pages), `LaterScreen`, `LogScreen`, `GroceryPage`, `TaskPage`, `SettingsScreen`, `AddSheet`.
  - `CaptureUi`: the log bar and `Field`. A field grows up to 4 lines, with a button for a big editor.
  - `Gestures`: `SwipeReveal` and `SwipeOption`.
  - `BuddyArt` (Tiko), `AppAssets` (cached places, tips and festivals), `Common`, `App` (routes).
- **ShareActivity.kt**: the small "Save to uptime" card used when sharing from another app.

## 5. What the app does now (the agreed behaviour; the full list is in `docs/spec.md`)

**Tasks**
- A task with a time is due then. A task with only a day is due by the end of that day.
- When its time passes and it isn't ticked, it moves to the **Backlog**.
- A repeating task (e.g. daily at 5 PM) is one occurrence per scheduled day.
  - Once today's is done, or has gone to the Backlog, it doesn't show as "next" anywhere.
  - It comes back after midnight on its next scheduled day.
- Reminders ring with sound, at the task's time or the chosen minutes before.
  - A repeating task's reminder doesn't ring on a day it's already done.
  - Settings has "Send a test reminder in 1 minute".

**Today**
- Tiko: a smaller robot in his room, living random daily activities.
- Steps, calories and the log bar.
- **"Your day"**: only today's tasks.
- A link under it: "Backlog · N missed today ›", which opens the Backlog page. (The old timeline was removed.)

**Typing (everywhere)**
- Fields grow up to about 4 lines, with an expand button that opens a big editor (cursor at the end).
- No field gets focus by itself when a page opens.
- Page content ends above the keyboard.

**Now**
- Swipe right: done. Swipe left: **Later** / **Delete**.

**Later**
- The input box grows like every field.
- Swipe right: done. Swipe left: **Now** / **Delete**.
- I've decided to remove the Later tab eventually, but not yet.

**Notes**
- Tiles open: Now, Backlog, Later, Log, Learnings, Purchase list, Grocery.
- **Backlog**:
  - Rows have "Did it" (marks it done late) and "Let go" (deletes it, with Undo).
  - Missed days of a repeating task are grouped into one row.

**Log**
- One bar: the growing text field, plus icons for voice, photo and search, plus **Ask** and **Log**.
- The search icon turns the same bar into search; ✕ turns it back.
- Lines typed or said anywhere are understood:
  - "add socks to purchase list" → Purchase list.
  - "add tomato to grocery" → Grocery.
  - "remind me…", "call …", "by friday" → a task.
  - Anything else → the log.
  - Claude is only the fallback.

**Ask**
- Answers from the whole database: steps, crowns, streaks, goals, calories, weight, backlog, walking consistency over a week or month, and so on.

**Grocery**
- Opens on the shopping list, in big rows.
  - A tap ticks an item (struck through, moved to the bottom). A second tap unticks it. A tap never removes anything.
  - Swipe left removes, with Undo.
- **"Add items"** opens the picture picker (and holds "Clear list").
- **"Done shopping"** clears the ticked items and logs the trip.
- It stays separate from the Purchase list.

**Move**
- Live steps, distance with place pictures, calories, crowns on days the goal is hit, week and month views, exercise goals, workouts.
- Tip of the day: a different kind each day (health, character, Ayurvedic, unusual).
- Brisk walking was **removed** at my request.

**Sharing from another app**
- A small card: Log · Now · Later, plus an optional note. The full app doesn't open.

**Widgets**
- Now: backlog first, tick from the home screen.
- Voice Ask/Log.
- Grocery checklist.
- Steps: a ring, steps of the goal, and crowns this month.

**Settings**
- Reminders status, with fix buttons.
- Morning brief: days and time; lists only today's tasks.
- Goal notifications on/off.
- Theme: follows the phone, or pick light or dark.
- Steps status.
- The last 3 AI calls.
- Backup.
- Places.
- An error card if the app ever closed.

**Speed**
- No file parsing or heavy database work while a page is drawn.

## 6. Decided NOT to do

- App lock.
- Editing log text.
- Changes to backup.
- A Claude weekly review.
- Showing API credit or cost.
- Moving a task to the Backlog by hand.
- "Next tomorrow" lines.
- Spent and Bills tracking: removed earlier.
- The 3D exercise coach: removed earlier.

## 7. Ideas only discussed (not started)

- **News tab:** a lightweight "stay up to date" section (major events plus my interests, e.g. travel), simple explanations, and a Claude "explain from basics" button. Undecided whether it goes inside uptime (maybe replacing Later) or becomes a separate app. Discuss and finalize before building.
- A watch app, maybe later.

## 8. Bug history (so it doesn't come back)

- **Done shopping closed the app on Android 8–10.**
  - Cause: an SQLite UPSERT (`ON CONFLICT … DO UPDATE`) that needs SQLite 3.24.
  - Fixed with an UPDATE, then an INSERT if nothing was updated.
  - `OldPhoneSafetyTest` now reads the code for any SQL newer than SQLite 3.18.
- **523,832 steps in one day.**
  - Cause: two step listeners plus a restart heuristic.
  - Fixed with one shared listener and plausibility checks.
- **Swiped-open rows acting on the wrong item after the list changed.**
  - Fixed: every swiped list row is keyed by its id.
- **Reminders never created from the log bar.**
  - Fixed with the task-words rule.
- **Repeating task re-armed today after it was done.**
  - Fixed: marked days are skipped.
- **Widgets showing "Problem loading widget".**
  - Fixed: widgets are redrawn on app start and after an update.
  - Widget errors can no longer crash the app.
- **Keyboard opening by itself on Android 8.**
  - Fixed with focus parking.
- **Grocery search hiding the last items behind the keyboard.**
  - Fixed with imePadding.
- **Swipe buttons couldn't be tapped.**
  - Fixed by the order of modifiers in SwipeReveal.
- **Tip of the day stuck on one kind.**
  - Fixed: tips are spread evenly across kinds.
- **Known flaky test:** `GesturesTest.totalsAlwaysMatchTheLog` depends on the time of day. It isn't a real bug.

## 9. Test safety nets worth knowing

- `TapEverythingTest`: on all 14 pages with a phone full of data, it taps every button and everything those taps open, runs every swipe action and types into every field. About 1,500 actions; nothing may crash.
- `OldPhoneSafetyTest`: no SQL too new for old phones, Done shopping, the crash card, and keyed swipe rows.
- `SpecRoundTest`, `TodaySpecTest`, `BacklogTest`, `AgendaTest`, `StepMathTest`, `StepSensorTest`, `ReminderPathTest`, `AskEverythingTest`, `ListWordsTest`, `ThemeAndWidgetTest`, `NoAutoFocusTest`, `OldAndroidTest` (CI only, SDK 26–28).
- **Limit:** Robolectric uses the computer's SQLite and APIs, not the phone's. Bugs that only happen on a real phone need static checks like the ones above, plus the crash card in Settings. If the app ever closes, open Settings → "The app closed on an error" → Copy, and paste it into the chat.

## 10. Where we left off

- The last request was: fix the Done shopping crash, and check every element and button on every page for bugs and performance. **Done**, and delivered in `uptime.apk`.
- Next: whatever I bring up. Discuss first and update `docs/spec.md` before building anything big.


---

# LAN Share (the earlier app)

## 11. What it is

- A personal app for **phone ↔ laptop file sharing and copy/paste over home Wi-Fi**.
  - Direct, with no cloud, no login and no internet.
  - Same Wi-Fi only.
- **GitHub:** `NikhilChinna9579/lan-share`.
  - Branch `main`. All feature branches are merged; the last was PR #8 `links-battery`.
- **Apps:**
  - Android, Kotlin: package `com.nikhil.lanshare`, version 0.6.
    - minSdk **29** (Android 10), because the protocol needs TLS 1.3. So it does **not** run on my Android 8.1 Vivo.
  - Windows laptop, Go 1.24: `lanshare.exe`, a small window plus a tray icon.
- **Docs:**
  - `README.md`
  - `docs/ARCHITECTURE.md`: every decision, with the alternatives rejected. I wanted to learn system design from it.
  - `protocol/PROTOCOL.md`: the wire contract both apps implement.
- **Name:** keeping "LAN Share" (I want "share" in the name in case it's ever on the Play Store).

## 12. What it does now

- **Pairing:**
  - Phone ↔ laptop: scan the laptop's QR code.
  - Phone ↔ phone: a 6-digit code.
  - Devices find each other again over mDNS when Wi-Fi addresses change.
  - Online/offline presence for each device.
- **Sending files:**
  - Both ways; files or whole folders (subfolders kept).
  - Into any shared folder or subfolder, or a new folder made on the spot.
  - Live progress, time taken, speed, Cancel and Retry.
  - Big transfers that get cut off resume where they stopped.
- **Getting files from the other device:** browse its shared folders (folder symbol beside each device), or search them all by name.
- **Shared clipboard (both ways):**
  - Copy on the laptop: a small **Copied** box appears outside the app with Copy/Dismiss, or a phone notification with a Copy button. Nothing replaces the clipboard silently.
  - Phone → laptop: through the **Quick Settings tile** and "Send copied text". A small centered window lists the devices with Send beside each.
  - I don't want third-party zero-tap clipboard sync (e.g. SwiftKey).
- **Latest features:**
  - An **Open** button for links shared between devices.
  - The **phone's battery level** shown on the laptop.
- **My choices in the app:**
  - Which folders are shared.
  - Ask before receiving (Accept/Decline).
  - Whether others may browse my files.
  - Device names.
  - The laptop's default folder.
- **Recent activity**, with a Clear button (phone and laptop).
- **First start** asks for permissions the Android way: system dialogs one after another.
- **The notification** comes back if swiped away.
- **Security:**
  - Mutual TLS 1.3 with pinned keys.
  - Nothing outside the shared folders is reachable.
  - The laptop's key is encrypted by Windows (DPAPI).
- **Windows extras:**
  - Explorer "Send to", drag and drop, install, start with Windows, a firewall fix.
  - Send/Browse become symbols in a narrow window.
  - Anything antivirus distrusts was removed. CI runs a Microsoft Defender scan of the .exe, because a clean install matters most.

## 13. Build and CI (LAN Share)

- **`.github/workflows/build.yml` ("build and test"):**
  - Runs by hand only, with suites to pick.
  - The Go job vets, tests and builds a `fakephone` simulator, then `lanshare.exe` with its icon.
  - Windows end-to-end tests run on Linux and on real Windows, using the simulated phone.
  - The Android emulator test is optional and slow (~10 min).
  - When every test passes, the latest `lanshare.exe` and `lanshare.apk` are force-pushed to the **`builds` branch**.
- **`.github/workflows/release.yml`:** publishes the `builds` branch as a GitHub Release, given a version such as `v0.6.0`.
- **Install:**
  - Phone: allow "install unknown apps".
  - Laptop: SmartScreen warns because the app isn't signed → More info → Run anyway.
- **Local build:** `cd windows && go build ./cmd/lanshare`; Android via Gradle or Android Studio.
- **Code:**
  - `windows/internal/`: client, clipboard, files, identity, mdns, presence, protocol, server, transfer, trust.
  - `android/app/src/main/java/com/nikhil/lanshare/`: Hub, PeerConnection, PhoneServer, Transfer, Clip, ClipTile, ClipSendActivity, OpenLinkActivity, SharedFolders, Approvals, Presence, Identity, DeviceStore, ReceiveService, and others.

## 14. Decisions (LAN Share)

- **Removed (may come back later):**
  - Voice recognition entirely: the "Hey Jarvis" wake word and the assistant.
  - The floating bubble on phone and laptop.
  - The laptop's typed-command chat.
  - The earlier skill-registry and "one assistant drives all tools" plan is on hold.
- **Dropped:**
  - Internet / different-network sharing (it would add delay). It stays same-Wi-Fi only; I reconsidered and said no again.
  - Online AI.
  - The notes and price-tracker add-on ideas.
- **Mac version:**
  - I wanted Mac ↔ Android and Mac ↔ Mac.
  - I have an iPhone and an iPad but no Apple developer account.
  - Set aside for now to focus on Android.
- **Priorities for every feature:** seamless, reliable, lightweight, no noticeable delay.
- **How I like it built:**
  - Requirements → architecture → MVP, step by step.
  - Claude can implement agreed batches on its own (test, fix, move on) and only stops for urgent issues or approvals.
- **Status at handoff:** stable. There's no open work. Next step is whatever I bring up.

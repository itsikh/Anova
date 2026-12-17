# Anova Precision Cooker — Android App Product Spec

> Living document. Update when decisions change.
> Last updated: 2026-03-12

---

## 1. Goal

A clean, reliable Android companion app for the **Anova Precision Cooker 3.0** that lets the
owner monitor and control the device comfortably from their phone — including background
monitoring, scheduling, history, and proactive alerts.

---

## 2. Device & Connectivity

| Item | Value |
|---|---|
| Device | Anova Precision Cooker 3.0 (`type: a7`) |
| cookerId | `PmDD2Pils28ooooEMuAMY0` |
| Transport | Cloud only (no local Wi-Fi / BLE for PC3) |
| Protocol | WebSocket via `anovaculinary.io` (reverse-engineered, unofficial) |
| Auth | Google account (`itsik.harel@gmail.com`) → Firebase → Anova JWT |

See `docs/anova-token-management.md` for the full auth chain.

**Official API first:** the app connects with an Anova Personal Access Token (official
developer API) when one is saved, and uses the account login above only as a fallback.
See `docs/anova-cloud-connection.md` → "Official API first".

---

## 3. Feature List

### 3.1 Monitor (main screen) — "Bedside" design

Built to be read half-asleep from across the room: true black, one huge reading, one sentence, one panel of actions. Only one state is shown at a time.

- [x] **Water temperature** in huge thin numerals; under it a plain sentence ("Holding steady at 72.0°. Done tomorrow at 11:58." / "Heating up to 63.0°. No timer set."), a note if the last reading is over 3 min old
- [x] **Status** at top left (Cooking / Heating up / Ready / Reconnecting / Cooker offline / Not connected, or the acknowledged alarm); **⋯ menu** at top right: History, Schedule, Presets, Temperature alerts, Connection, Settings, Disconnect
- [x] **Protection line** (blue) while the cook guard is on: "Protected overnight · alarms armed", or time spent below the safe line / without readings so far (amber)
- [x] **Cooking panel**: Temp and Timer tiles open bottom sheets (−/+ steppers, quick picks, "+30 m / +1 h" chips, finish time preview, "type exact" for the old dialogs); **Hold to stop** (1.2 s hold with a fill; a tap says "Keep holding"; screen readers get a normal action)
- [x] **Ready panel**: the first three presets as tiles + Custom (start sheet: temperature + timer chips), one big "Start · 72.0° for 24 h" (or the current setpoint), "Start later…" → Schedule
- [x] **Reconnecting / cooker offline** (amber / red): "Try now" (cuts the retry wait short, or connects) and Connection
- [x] Not connected: Connect + Connection settings + which account/token is used; not signed in: access-token / Google sign-in panel
- [x] **Start / Stop cook** — `CMD_APC_START` (target °C + timer in one command) / `CMD_APC_STOP`
- [x] **Change target temperature** — `CMD_APC_SET_TARGET_TEMP` (always `unit: "C"`, 0–95 °C)
- [x] **Change timer** — `CMD_APC_SET_TIMER`; verified against the next state push, falls back to re-sending `CMD_APC_START` with the new timer

#### Alarm screen (full-screen takeover)

- [x] While a cook-guard alarm rings, a red full-screen page covers **every** screen (drawn above navigation): what happened in big words, the facts (target, time left, water now, lowest, last reading), and one action — **Resume cook** (stopped), **Try to reconnect now** (no connection / no readings) — plus **"I'm on it — stop the alarm"** (acknowledges that alarm only). Several alarms: the most urgent first (stopped → too cool → fault → low water → offline → no connection → no readings)
- [x] Min/max temperature alerts use the same screen (Snooze 5 min / I'm on it)
- [x] Touches and Back can't slip past it to the screen behind
- [x] **Over the lock screen**: a new (non-silent) guard alarm carries a full-screen intent that wakes the display and opens the alarm screen even when locked; the app shows over the lock screen only while an alarm rings, and opening by the alarm itself doesn't silence the sound (opening the app yourself does). Android 14+ needs "full-screen notifications" allowed — the Settings checklist checks it

### 3.2 Scheduling

- [x] Schedule a **Start** or **Stop** command at a specific date + time (date/time pickers; must be in the future)
- [x] Phone must be on; the app need not be open — an exact alarm starts the foreground service, which connects and runs the command. Alarms are re-armed after reboot / app update. Entries more than 15 min late (phone off) are marked *Missed* instead of running late
- [x] If device unreachable at scheduled time: retry on a configurable interval
- [x] Alert the user if device remains unreachable after retries (respects the *Schedule failed* toggle)
- [x] One-time schedules only (no recurrence)
- [x] A schedule being executed shows *Running…* and can't be edited meanwhile; editing or deleting it during retries cancels that run. If the app had to connect just for a schedule and nothing is cooking afterwards, it disconnects again
- [x] Schedule list: view, edit, delete upcoming schedules; past entries show Done / Failed / Missed with the reason (kept 30 days)

### 3.3 History

- [x] Continuous temperature logging while connected
- [x] Configurable sample interval (default: **60 min**; range: 1 min – 24 h)
- [x] Retention: **30 days** (configurable: 7, 14, 30, 60, 90 days)
- [x] **Per cook** (last 30 days): readings are grouped into cooks — running stretches; a stop and restart within 2 h stays one cook ("stopped once"). Each cook has a one-line verdict: *All good*, *Stopped once/N×*, *Below line* (time below the safe line after first reaching the target, with the lowest temperature), or *Gaps in record* (≥ 10 min with no readings)
- [x] **In-app graph** of the selected cook (newest by default; tap an earlier one to show it): temperature over real time, the safe line dashed in blue, the target faint; recording gaps break the line
- [x] **Export**: share as CSV (date, temp, target, unit, status, timer_remaining), in the display unit

### 3.4 Alerts & Notifications

#### Active-cook notification (persistent, shown while device is Running)
- Shows: current temp · target temp · timer remaining
- Action buttons: **Stop** | **+1 hour**
- Updated on each poll cycle

#### Temperature threshold alerts
- Configurable min temp / max temp
- Trigger: sound alert (loud heads-up, not full-screen)
- Respects neither DND nor silent mode (`AudioManager.STREAM_ALARM`, `IMPORTANCE_HIGH`)
- Settable from a dialog (gear icon in top bar)
- Evaluated in the background (not only while the screen is open); breach must persist 45 s, repeats every 2 min until acknowledged/snoozed; min alarm arms only after the target was reached

#### Event alerts (each configurable on/off in Settings)
| Event | Default |
|---|---|
| Cook finished (timer → 0) | On |
| Temperature reached target | On |
| Device went offline / unreachable | On |
| Scheduled command failed | On |
| Cook started (detected remotely) | Off |

#### Cook guard (overnight protection)
While a cook runs — and after it stops unexpectedly — the cook guard watches for failure. Each of these is a **critical alarm**: alarm channel (through Silent/DND), sound looping up to 1 min, repeated every 2 min until **Acknowledge** (swiping only stops the sound):

| Alarm | Fires when |
|---|---|
| Cook stopped | Not cooking (idle or any other cooker mode) for 30 s, not stopped from this app, timer not at its end — judged by when the stop was first seen (longer grace while an app change may be restarting the cook). Has a **Resume cook** button; the alarm names unusual cooker modes |
| Cooker offline | The cloud reports the cooker offline for 90 s (measured on the clock, even if no further update arrives) |
| Lost connection | Not connected and no fresh reading for 10 min, whatever the cause (cloud, network, sign-in, local link) |
| No readings | Connected but no fresh reading for 15 min (updates normally arrive every ~20 s; longest gap seen ~2 min) — also forces a reconnect. A reading is fresh only if the cloud's own `updatedTimestamp` advanced (a reconnect replays the last state); only fresh data clears it, and it and *Lost connection* are treated as one outage (no double ring, no false "restored") |
| Water low | Below the food-safety line (default 54.5 °C; 5° under target for cooks set below it) for 2 min, once the water had reached the target |
| Water level low / Heater fault | The cooker's own `lowWater` and `triacsFailed` flags |

- The app **never gives up reconnecting** while you want to be connected: after the quick attempts it keeps trying every 2 min during a cook (5 min otherwise), and an empty device list mid-session (cooker powered off) is retried rather than treated as "no cooker"
- **Time below the safe line** is tracked from real readings (gaps over 15 min count as "no data", not guessed) and shown on the main screen and in alerts
- **Auto-resume** (Settings → Cook Guard, off by default): a cook that stopped unexpectedly is restarted at the same target with the time left to its planned end — at once if the cooker had just been offline or restarting (power cut), otherwise only after the alarm has rung 5 min unanswered, so a stop pressed on the cooker can be acknowledged first. Up to 3 automatic attempts per cook, waiting while the cooker is unreachable; acknowledging, stopping from the app or disconnecting cancels a pending restart
- The low-temperature threshold alarm is **on by default** and stays armed after an unexpected stop
- "Finished" means the timer had ended and the cook wasn't seen running more than 10 min past the end (a cooker holding temperature past its timer that then stops is an unexpected stop)
- Auto-resume doesn't run while the cooker reports low water or a fault (restarting into an empty bath is no fix), and a fault isn't taken as power-cut evidence
- Cancelling a reconnect while a cook is guarded asks for confirmation, like Disconnect, and says protection will be off
- Local Wi-Fi / Bluetooth: the setpoint is read with `read set temp`, so cooks are guarded there too (not verified on hardware)
- Each alarm is acknowledged on its own (it rings again if the problem clears and comes back). Acknowledging "Cook stopped" ends the guard for that cook; a stop from this app, the timer ending, or Disconnect end it silently ("Cook finished" is posted when the timer ends)
- Every deadline is measured on the clock from saved times (last fresh reading, offline since, idle since) and re-checked on every update and wake-up, so deep sleep can't postpone an alarm. The guarded cook — including acknowledged alarms — is saved, so protection survives the app being killed (unacknowledged alarms ring again after a restart; connection alarms wait 1 min for the reconnect). A system alarm wakes the app every ~5 min during a cook; when a deadline falls sooner (a stop to confirm, the cooker offline, data going stale, water below the line, an alarm repeat) it is set as an alarm-clock alarm for that moment — the kind Android delivers on time in deep sleep (it briefly shows the alarm icon). Each wake-up nudges a stalled reconnect and re-arms the next one, even if a check fails; the monitoring service stays running while a cook is guarded; the CPU is kept awake only while an alarm is ringing or briefly while reconnecting
- Settings → Background & Battery checks battery, notifications, background restriction, *Alarms & reminders* and alarm volume, with a **Test alarm** button

#### When each event alert fires
- **Cook finished** — the cook went idle within ~2 min of its timer's end (the end time is tracked continuously, so infrequent pushes don't matter); if a change from this app was just made, it's confirmed 30 s later first
- **Cook stopped / offline / lost connection** during a cook — critical alarms, see *Cook guard* above. Without a cook running, a lost connection is a single "Anova offline" notice
- **Target reached** — once per cook and target; water hovering around the setpoint doesn't re-alert, and a cook already at temperature when first seen (e.g. after a reconnect) doesn't alert
- **Cook started** — only starts not made by this app (button, preset, schedule, or a temperature/timer change)
- **Access token rejected** — once per token (an hourly re-try of the same token doesn't re-alert); "sign-in expired" only when no working token
- Stale alerts are removed when no longer true (e.g. "finished"/"target reached" when a new cook starts, "offline" on reconnect)

#### Alert behaviour
- All alerts: loud heads-up notification (expanded text for long messages)
- The alarm sound is played only if notifications — and that alert category — are enabled; swiping the alert away or opening the app stops it
- Vibration on/off uses its own notification channel per setting, so changes made in system notification settings are kept
- The persistent cook notification is the normal channel

### 3.5 Home Screen Widget

- Shows: device status · current temp · timer remaining
- Updates on each poll cycle (requires background service running)
- Taps open the app

### 3.6 Settings

Order: **Ready for an overnight cook** card on top (green when all 6 phone checks pass — battery optimization, background activity, notifications, alarm screen over the lock screen, alarms & reminders, alarm volume — with Test alarm; failing checks listed with a Fix button, the rest behind "Show all"), then Cook guard, Alarm sound, Cooker (account/token status, unit, event alerts), App (GitHub token, updates, backup, support), and **Advanced settings** collapsed (history sampling/retention, schedule retries, auto-min threshold, reconnect intervals). The app is always dark (the old Light/System theme choice was removed with the Bedside design).

**App updates** (`AutoUpdater`, GitHub Releases): checked automatically when the app comes to the front (at most every 30 min) and every 6 h in the background (inexact alarm, re-armed on boot/update); setting "Check for updates automatically" (default on). A find shows "Update to vX — Install now / Later" in the app (hidden while an alarm rings; "Later" holds until the next app start), or a notification with **Install** when found in the background. Install = download + `PackageInstaller` session with `USER_ACTION_NOT_REQUIRED` (Android 12+, `UPDATE_PACKAGES_WITHOUT_USER_ACTION`): an app updating itself installs with no system dialog; if Android still asks, its confirmation is shown. The one-time "Install unknown apps" permission is still needed. After the update a notification "Anova updated to vX — tap to open"; the service and cook guard restart by themselves.

**Lost permissions are reported** (`PhoneReadiness`): Android can take a permission back on its own — an app update reset "full-screen notifications" (#31), phones put apps back to sleep. The checks that were OK are saved; after an update or reboot, and at every cook-guard heartbeat, one that has gone missing posts a notification ("The lock-screen alarm is off — … Tap to turn it back on") that opens that exact system setting. During a guarded cook the main screen also shows "Not fully protected: … — tap to fix". Alarm volume is shown but never notified (turning it down is normal).

| Setting | Default | Notes |
|---|---|---|
| Temperature unit | Celsius | Toggle C / F |
| History sample interval | 60 min | 1 min / 5 min / 30 min / 1 h / 24 h |
| History retention | 30 days | 7 / 14 / 30 / 60 / 90 days |
| Background poll interval | 30 s | 10 s – 5 min (cloud transport) |
| Schedule retry interval | 60 s | 30 s / 1 / 2 / 5 min — how often to retry an unreachable device |
| Schedule max retries | 5 | 0 / 3 / 5 / 10 — after this, show "unreachable" alert |
| Alert: cook finished | On | |
| Alert: temp reached target | On | |
| Alert: device offline | On | |
| Alert: scheduled command failed | On | |
| Alert: cook started remotely | Off | |
| Cloud account info | — | Email, session expiry, Re-authenticate |

---

## 4. Background Operation

The app uses a **foreground service** (`AnovaMonitorService`) to:

1. Maintain the WebSocket connection while the app is in the background
2. Poll device state on the configured interval
3. Log temperature readings to Room DB
4. Fire alert notifications
5. Execute scheduled commands at their due time
6. Update the home screen widget
7. Keep the Anova JWT fresh (see `docs/anova-token-management.md`)

The foreground service shows a persistent notification while running (Android requirement).
This is separate from the cook-status notification.

**Permissions required at startup:**

| Permission | When prompted | Why |
|---|---|---|
| `POST_NOTIFICATIONS` (Android 13+) | On first launch | All alerts |
| `FOREGROUND_SERVICE` | On first connect | Background monitoring |
| `RECEIVE_BOOT_COMPLETED` | On first connect | Restart service after reboot |
| `USE_EXACT_ALARM` (Android 12+) | On first schedule | Precise scheduled start/stop |
| `SCHEDULE_EXACT_ALARM` | On first schedule | Same |

BLE / Wi-Fi permissions are requested only if those transport modes are selected (currently
neither is used for PC3).

---

## 5. WebSocket Protocol

### Connection

```
wss://devices.anovaculinary.io/?token=<ANOVA_JWT>&supportedAccessories=APC,APO&platform=android
```

### Inbound events (server → app)

| Event type | Meaning |
|---|---|
| `EVENT_APC_WIFI_LIST` | Device list; extract `cookerId` |
| `EVENT_APC_STATE` | Live device state push |

### Outbound commands (app → server)

| Command | Payload fields | Effect |
|---|---|---|
| `CMD_APC_REQUEST_DEVICE_STATUS` | `cookerId` | Request current state |
| `CMD_APC_START` | `cookerId` | Start cook |
| `CMD_APC_STOP` | `cookerId` | Stop cook |
| `CMD_APC_UPDATE_COOK` | `cookerId`, `targetTemp`, `timerSeconds` | Update temp or timer |

### State fields of interest (`EVENT_APC_STATE`)

```json
{
  "type": "EVENT_APC_STATE",
  "body": {
    "cookerId": "PmDD2Pils28ooooEMuAMY0",
    "status": "cook" | "idle",
    "targetTemp": 72.0,
    "currentTemp": 71.99,
    "unit": "c",
    "timer": {
      "running": true,
      "initial": 3240,
      "elapsed": 855
    }
  }
}
```

`timerRemaining = timer.initial - timer.elapsed` (seconds)

---

## 6. Tech Stack

| Layer | Choice |
|---|---|
| Language | Kotlin |
| UI | Jetpack Compose + Material 3 |
| Theme | `AnovaTheme` — Anova orange `#FF8B01`, dark navy `#07131C` |
| DI | Hilt |
| Async | Kotlin Coroutines + Flow |
| Networking | OkHttp (WebSocket) |
| Persistence | Room (history) + DataStore (settings) + EncryptedSharedPreferences (tokens) |
| Auth | Firebase REST API + `AnovaFirebaseAuth` |
| Background | Foreground Service |
| Widget | AppWidget (Glance API) |
| Charts | Compose Canvas (custom) |

---

## 7. Implementation Phases

### Phase 1 — Fix auth + WebSocket transport
- [x] Fix Android Google sign-in (signInWithIdp state format issue)
- [x] Rewrite `AnovaCloudTransport` to use WebSocket (`anovaculinary.io`)
- [x] Firebase refresh-token storage + auto-refresh; revoked sessions detected and surfaced as "Sign in again" (Anova JWT not needed)
- [x] Show session state in Settings

### Phase 2 — Control
- [x] Start / Stop cook buttons on Monitor screen
- [x] Inline temperature edit
- [x] Inline timer edit
- [x] Background foreground service (keep WebSocket alive)
- [x] Persistent "cook active" notification with Stop / +1h actions

### Phase 3 — Alerts
- [x] Threshold alerts (loud, alarm channel)
- [x] Cook finished alert
- [x] Temp reached target alert
- [x] Device offline alert
- [x] Per-alert toggles in Settings

### Phase 4 — History
- [x] Configurable sample interval (Settings)
- [x] Configurable retention (Settings + Room prune)
- [x] In-app graph (Compose Canvas — no chart library)
- [x] CSV export + share

### Phase 5 — Scheduling
- [x] Schedule entity + DAO
- [x] Schedule UI (list + create/edit screen)
- [x] Scheduler in foreground service (AlarmManager for exact timing)
- [x] Retry logic + "unreachable" alert
- [x] Permissions flow (USE_EXACT_ALARM)

### Phase 6 — Widget + Polish
- [x] Home screen widget (Glance API)
- [x] All permissions requested on startup
- [x] Temperature unit toggle (C/F) wired everywhere
- [x] Theme selector (Dark / Light / System)
- [x] Settings screen complete

---

## 8. Known Constraints & Decisions

| Decision | Rationale |
|---|---|
| Cloud-only transport | Anova Precision Cooker 3 does not expose local TCP/BLE |
| Foreground service (not WorkManager) | Need persistent WebSocket connection + exact scheduling |
| Loud alarm channel for threshold alerts | User explicitly wants alerts even in DND / silent |
| No recurring schedules | User confirmed one-time only |
| Dark theme default | User preference |
| Celsius default, both units supported | User preference |
| Celsius is the internal unit everywhere (state, thresholds, schedules, presets, commands) | The cloud pushes both units and accepts commands in °C; converting only at display/input removed a class of °F/°C mix-up bugs |
| Threshold alarms evaluated in a singleton (`TemperatureAlarms`), not the ViewModel | Alarms must fire while the app is in the background |
| 30-day history, 60-min sample default | User preference |
| App must be running for scheduling | Cannot schedule on-device; phone sends command |
| Firebase refresh token stored | Single sign-in, auto-refresh → see token-management.md |

---

## 9. Files & Key Classes

```
app/src/main/java/com/template/app/
├── anova/
│   ├── AnovaDeviceState.kt        — device state data class (currentTemp, targetTemp, …)
│   ├── AnovaRawState.kt           — raw poll result from transports
│   ├── AnovaRepository.kt         — single source of truth, routes to active transport
│   ├── AnovaSettings.kt           — DataStore settings
│   ├── cloud/
│   │   ├── AnovaCloudConfig.kt    — API URLs, keys
│   │   ├── AnovaCloudTransport.kt — WebSocket transport (Phase 1 rewrite)
│   │   ├── AnovaFirebaseAuth.kt   — Firebase ID token + Anova JWT management
│   │   └── AnovaCloudModels.kt    — JSON models
├── notifications/
│   └── AnovaAlertManager.kt       — notification channels + posting
├── history/
│   ├── TemperatureReading.kt      — Room entity
│   ├── TemperatureReadingDao.kt
│   └── AnovaDatabase.kt
├── schedule/                      — Phase 5 (new)
│   ├── ScheduleEntry.kt
│   ├── ScheduleDao.kt
│   └── AnovaScheduler.kt
├── service/                       — Phase 2 (new)
│   └── AnovaMonitorService.kt     — foreground service
├── widget/                        — Phase 6 (new)
│   └── AnovaWidget.kt
└── ui/
    ├── theme/
    │   ├── AnovaTheme.kt          — Material 3 scheme (always the dark "Bedside" one)
    │   └── Night.kt               — Bedside palette + shared pieces (panel, buttons, tiles, top bar)
    └── screens/
        ├── monitor/               — Main screen; AlarmTakeover (alarm screen + AlarmHost),
        │                            CookSheets (temp / timer / start sheets), HoldToStopButton
        ├── history/               — Per-cook list + graph + export (CookHistory: grouping)
        ├── schedule/              — Phase 5 (new)
        └── settings/              — Settings
```

---

## 10. Auth Flow Quick Reference

See full details in `docs/anova-token-management.md`.

```
First launch:
  User taps "Sign in with Google"
    → WebView OAuth → Firebase ID token + Refresh token
    → POST anovaculinary.io/authenticate → Anova JWT
    → Store Refresh token + Anova JWT + expiry in EncryptedSharedPreferences

Subsequent launches:
  AnovaFirebaseAuth.getValidTokenOrRefresh()
    → if Anova JWT valid (exp > now + 90d): use as-is
    → if Anova JWT within 90d of expiry: exchange Firebase Refresh → new ID → new Anova JWT
    → if Refresh token invalid: clear tokens, prompt re-auth

WebSocket uses Anova JWT in URL query param `token`.
```

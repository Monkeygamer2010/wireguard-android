# On-demand activation for WireGuard Android: Phase 1 design

Status: **approved 2026-12-08** (decisions in §11). Implementation is on branch `on-demand`.
Base: fork `master` = upstream `master` @ `e7b3a3c` ("gradle: remove unused settings", 2026-03-17).

---

## 0. Summary

Each tunnel gets optional iOS-style on-demand rules: **Mobile data** and/or **Wi-Fi**,
with an SSID filter of **Any SSID / Only these SSIDs / Except these SSIDs**. The rules
are stored outside the `.conf` file, in the app's existing DataStore. The rules map 1:1 onto the
`NEOnDemandRule` sets that wireguard-apple builds. Manual toggles behave as they do on iOS:
turning the switch off disables on-demand for that tunnel, and turning it on re-enables it.

No foreground service is used. Network changes are detected in two layers:

1. **When the app process is alive**, for example while a GoBackend tunnel is up, which keeps
   the process bound by the system: a normal `NetworkCallback`.
2. **When the process is dead**: *one-shot* `ConnectivityManager.registerNetworkCallback(request,
   PendingIntent)` wake-ups. They are "armed" after every evaluation, only for transitions away
   from the current state.

A GoBackend tunnel is started from the background by *binding* to its own `VpnService`, which
creates it, instead of calling `startService()`. `startService()` is forbidden from the
background on API 26+.

Nothing runs, registers or changes for users who never set rules. That covers no receivers
firing, no permissions requested and no UI rows shown. The only exception is the manifest
permission declarations listed in §7.

---

## 1. Research findings

### 1.1 How tunnels are toggled today (this repo)

| Path | Code | What it does |
|---|---|---|
| List / detail switch | `BaseFragment.setTunnelState()` → `VpnService.prepare()` consent → `ObservableTunnel.setStateAsync(State.of(checked))` → `TunnelManager.setTunnelState()` | foreground only |
| Quick Settings tile | `QuickTileService.onClick()` → `setStateAsync(TOGGLE)` on `lastUsedTunnel`; falls back to `TunnelToggleActivity` (which does `prepare()`) on failure | |
| TV | `TvMainActivity` → `setStateAsync(TOGGLE)` | no editor on TV |
| Remote control | `TunnelManager.IntentReceiver`: `SET_TUNNEL_UP/DOWN` (gated by "Allow remote control apps"), `REFRESH_TUNNEL_STATES`; calls `manager.setTunnelState()` directly | background; same `startService` limit applies |
| Boot | `BootShutdownReceiver`: **only for `WgQuickBackend`**, `restoreState(false)` if "Restore on boot" is set; saves state on shutdown | GoBackend gets no boot restore |
| Always-on | `GoBackend.setAlwaysOnCallback { restoreState(true) }`, fired from `VpnService.onStartCommand` when the system (not the app) starts the service | |
| Backend switch | `KernelModuleEnablerPreference` brings every tunnel down via `setStateAsync(DOWN)` then restarts | |

- `TunnelManager.setTunnelState()` → `backend.setState()` → updates `lastUsedTunnel` and saves
  the running set (`UserKnobs.runningTunnels`, key `enabled_configs`).
- **GoBackend** runs one tunnel at a time. Bringing one up takes the other down. For UP it calls
  `VpnService.prepare()` (throws `VPN_NOT_AUTHORIZED` if consent is missing), then
  `context.startService(VpnService)` if the service isn't running, waits 2 s for `onCreate`,
  pre-resolves endpoints (10 × 1 s retries), then `Builder.establish()`. `isAlwaysOn()` and
  `isLockdownEnabled()` exist (2025, Brandon T), but they call `VpnService.isAlwaysOn()`, which is
  **API 29+**. They throw if the service isn't running.
- **WgQuickBackend**: root + `wg-quick`. "Multiple tunnels" is a user knob, and there is no `VpnService`.
- **UserKnobs**: Preferences DataStore file `settings`. The pattern is a typed key plus a `Flow`
  getter and a suspend setter. **AdminKnobs** has one MDM restriction (`disable_config_export`).
- Manifest has no `ACCESS_NETWORK_STATE`, no location permissions and no notifications.
- The `ui` module has **no unit tests yet**. `tunnel` has JUnit 4 tests.

### 1.2 wireguard-apple (cloned at `2fec12a`, Feb 2023; the on-demand work is from 2021)

- **Model** (`ActivateOnDemandOption.swift`): `off | wiFiInterfaceOnly(ssidOpt) |
  nonWiFiInterfaceOnly | anyInterface(ssidOpt)`. `ssidOpt` is `anySSID |
  onlySpecificSSIDs([..]) | exceptSpecificSSIDs([..])`. "Non-Wi-Fi" means *cellular* on iOS
  and *ethernet* on macOS. The rule mapping (first match wins):
  - Wi-Fi only: `[ssid rules…] + Disconnect(nonWiFi)`
  - non-Wi-Fi only: `Connect(nonWiFi), Disconnect(wifi)`
  - any + anySSID: `Connect(any)`
  - any + SSID filter: `[ssid rules…] + Connect(nonWiFi)`
  - only-SSIDs: `Connect(wifi, ssids), Disconnect(wifi)`. except-SSIDs: `Disconnect(wifi, ssids), Connect(wifi)`
  - No matching rule → the OS leaves the tunnel as it is (for example, with no network).
- **Two separate flags**: the *rules*, edited in the editor's "On-Demand Activation" section,
  and *isOnDemandEnabled*, toggled by the main switch. Rules are kept when on-demand is disabled
  (commit `abaf1f1`).
- **Main switch with rules present** (list and detail): ON = `setOnDemandEnabled(true)`, and the OS
  then connects per the rules. OFF = `setOnDemandEnabled(false)` + deactivate. The switch
  shows ON when the tunnel is active **or** on-demand is enabled. It is tinted yellow when
  on-demand is enabled but the tunnel is inactive. The list shows an "On-Demand" caption, and the
  status reads "Inactive (On-Demand)" / "On-Demand Disabled".
- **Activating another tunnel** disables on-demand on the currently active one first (`a261d84`).
- **Saving rules in the editor**: when rules are *introduced* while the tunnel is active, the
  tunnel is deactivated and on-demand is enabled. When introduced while inactive, on-demand stays
  disabled until the user flips the switch. When rules are removed, on-demand is disabled and the
  tunnel state is left alone. Rule *changes* keep the enabled flag.
- **SSIDs**: a list editor with "Add connected: %@" and "Add new". The current SSID comes from
  `NEHotspotNetwork.fetchCurrent`, which iOS lets VPN apps call **without location
  permission**. The OS evaluates the rules itself, so iOS never needs location for on-demand.
  **Android has no such exemption.** This is the core trade-off for the cover letter.
- **Wording** (Base.lproj): "On-Demand Activation", "Cellular", "Wi-Fi", "SSIDs", "Any SSID",
  "Only these SSIDs", "Except these SSIDs", "Add connected: %@", "Add new", "Off", "Wi-Fi only",
  "Wi-Fi or cellular", "Cellular only", "On-Demand".

### 1.3 Mailing list history

The lore.kernel.org search returned HTTP 403 to automated requests, and x-lore.kernel.org didn't resolve.
I used the mail-archive.com mirror of wireguard@lists.zx2c4.com instead. Before you send, spend
two minutes on <https://lore.kernel.org/wireguard/?q=android+on-demand> to double-check.

- **2019-03-27** "any plans to bring the on demand feature to Android app?" (Arpit Gupta;
  [msg03694](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg03694.html)). "Currently
  using Tasker to achieve the same on Android but native support would be awesome." Replies were
  from users only ([msg03695](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg03695.html):
  "I don't think Android supports on-demand VPN in the way iOS does";
  [msg03700](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg03700.html): +1).
  **No maintainer reply.**
- **2019-06-08** "WireGuard as gateway; excluding private IPs"
  ([msg03864](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg03864.html)) asks whether
  the missing per-SSID/cellular on-demand is an Android limitation. No reply was found.
- **2019-11-27** "using wireguard intents from tasker?"
  ([msg04269](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg04269.html)). Jason: the
  intent path was disabled with `if (true) return;` because "the security model of allowing this
  … might take a bit more consideration … If you have a suggestion, feel free to share it."
  ([msg04290](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg04290.html)).
- **2020-03-22** Jason: "WireGuard for Android >= 0.0.20200322 supports Tasker integration now …
  Simply select the remote control option."
  ([msg04833](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg04833.html)). A user replied
  that this "allows for an on-demand connection, just like the mac/ios version"
  ([msg04834](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg04834.html)).
- **2022-04** "Is it possible to disable wireguard on specific Wi-Fi?"
  ([msg07193](https://www.mail-archive.com/wireguard@lists.zx2c4.com/msg07193.html)): another user
  request, with no maintainer reply found.
- **No on-demand/SSID patch for Android has ever been posted** (as far as the mirror shows).
- **Reading of the maintainer stance**: never explicitly rejected and never endorsed. The
  intents/Tasker route is the de-facto answer. That is why the RFC must ask directly.
- **Patch conventions**: recent app patches use `[PATCH android] ui: …` (Jason, 2023), and
  earlier ones used `[PATCH wireguard-android] …`. Applied patches carry `Signed-off-by`, and
  maintainers answer "Applied, thanks!". The archive copies don't show To/Cc headers (Phase 5).
- Recent non-Jason commits *did* land (2025–26: Harsh Shandilya, Brandon T's `isAlwaysOn`,
  L.W.Reek), so outside contributions are being applied.

### 1.4 Platform facts checked against AOSP source (not from memory)

- **PendingIntent network callbacks are one-shot.** `ConnectivityService.sendPendingIntentForRequest`
  sends only for `CALLBACK_AVAILABLE` and only once (`mPendingIntentSent`). On send-finished it
  releases the request after `CONNECTIVITY_RELEASE_PENDING_INTENT_DELAY_MS` (default **5 s**).
  The release looks the request up **by PendingIntent equality**, so re-registering the *same*
  PendingIntent within those 5 s gets the new registration silently killed. Registering while a
  matching network already exists fires **immediately**.
- `pendingListenForNetwork` does **not** add `NET_CAPABILITY_FOREGROUND` (callback-based listens do, for
  apps without `CHANGE_NETWORK_STATE`). We add it ourselves on API 28+. A background-kept mobile
  network (the "mobile data always active" option) lacks it, and gains it when Wi-Fi drops.
- `Vpn.establish()` only checks the owner UID and `BIND_VPN_SERVICE`, then binds the service with
  `BIND_AUTO_CREATE | BIND_FOREGROUND_SERVICE`. That is why the process stays alive while a GoBackend
  tunnel is up. `VpnService.onBind()` returns `null` for non-VPN intents, so binding with our own
  intent just *creates* the service. That is allowed from the background.
- SSID visibility: Android 8.1's `WifiStateMachine.syncRequestConnectionInfo` already hides
  SSID/BSSID without location permission (`canAccessFullConnectionInfo`), so **API 27 is the
  first level that needs location**, not 28. Location checks go through `LocationPermissionChecker`,
  which notes the fine-location app-op, so on API 29+ a background read needs "Allow all the time".

---

## 2. UX

### Editor (`TunnelEditorFragment`)
A new card after "Add peer", titled **"On-demand activation"**:

```
On-demand activation
[ ] Mobile data
[ ] Wi-Fi
    ( ) Any SSID   ( ) Only these SSIDs   ( ) Except these SSIDs   ← only if Wi-Fi checked
    ┌ SSIDs ──────────────────────┐  helper: "One per line"        ← only if Only/Except
    │ Home                        │
    └─────────────────────────────┘
    [ Add connected: Home-5G ]                                     ← if current SSID known
    ⚠ Location permission needed to recognize Wi-Fi names.  [Grant] ← only if missing
```
- Empty SSID list with Only/Except → saved as "Any SSID" (iOS `fixSSIDOption`). The list is
  trimmed of blank lines and de-duplicated, keeping order.
- Choosing Only/Except triggers the location rationale dialog (§7). The rules are saved even if
  the user declines, and the warning stays.
- Save follows iOS: introducing rules while the tunnel is UP enables on-demand. Introducing them
  while DOWN leaves it disabled until the switch is flipped. Removing rules disables it. Edits keep
  the current state. In every case the rules are evaluated right away.

### List and detail
- Switch `checked = state == UP || onDemandEnabled` (iOS). For tunnels without rules,
  `onDemandEnabled` is always false, so this reduces to today's expression.
- List row: a small **"On-demand"** caption (colorOnSurfaceVariant) between name and switch when
  on-demand is enabled. I suggest no yellow tint in v1: Material 3 has no
  "warning" switch colour, and the caption carries the meaning.
- Detail: a new **"On-demand activation"** card after the peers, shown only when rules exist.
  Rows: "On-demand: Wi-Fi or mobile data", "Except these SSIDs: Home", and the same
  permission/location warning row as the editor.
- Quick Settings tile: "active" mirrors the switch (`UP || onDemandEnabled`). On API 29+ the
  subtitle reads "On-demand".

### Manual actions (iOS semantics)
| Action | Tunnel has rules | Tunnel has no rules |
|---|---|---|
| Switch/tile/intent ON | enable on-demand (persisted) + evaluate now | unchanged behaviour |
| Switch/tile/intent OFF | disable on-demand (persisted) + bring down | unchanged |
| Bring up tunnel B on a single-tunnel backend | on-demand is disabled on every other tunnel first (iOS `a261d84`) | same; a no-op if nobody uses on-demand |

---

## 3. Rule semantics (pure function, unit-tested)

Network state `N`: the non-VPN networks with `INTERNET` (and `FOREGROUND` on API 28+):
**WIFI(ssid?)** if any is Wi-Fi, else **OTHER** if any exists (mobile, ethernet, Bluetooth tether),
else **NONE**.

| N ↓  /  rules → | Mobile only | Wi-Fi only | Wi-Fi + Mobile |
|---|---|---|---|
| NONE | — | — | — |
| OTHER | UP | DOWN | UP |
| WIFI, Any SSID | DOWN | UP | UP |
| WIFI, Only list, SSID ∈ list | DOWN | UP | UP |
| WIFI, Only list, SSID ∉ list / unknown | DOWN | DOWN | DOWN |
| WIFI, Except list, SSID ∈ list | DOWN | DOWN | DOWN |
| WIFI, Except list, SSID ∉ list / unknown | DOWN | UP | UP |

"—" means leave the tunnel as it is (like iOS when no rule matches). **An unknown SSID** (no
permission, location off) **never matches a list**. For your rule (Wi-Fi + Mobile, Except
"Home"), that fails safe: the tunnel comes up rather than staying down.

---

## 4. Storage

All in the existing `settings` Preferences DataStore. Nothing goes in `.conf`, zip export or the
config store.

- `on_demand_rules/<tunnel name>` → small JSON object
  `{"mobile_data":true,"wifi":true,"ssids_mode":"except","ssids":["Home"]}` (Android's built-in
  `org.json`; unknown keys ignored, so the format can grow).
- `on_demand_tunnels` → string set of tunnel names with on-demand *enabled*. This mirrors the
  existing `enabled_configs` set.
- Rename and delete move or remove both entries in one `edit {}` transaction
  (`TunnelManager.setTunnelName/delete`).
- Loaded once in `TunnelManager.onTunnelsLoaded()` into two `@Bindable` properties on
  `ObservableTunnel`: `onDemandRules`, `isOnDemandEnabled`.
- `allowBackup="false"` already, so nothing new leaks into backups.

---

## 5. Components

```
model/OnDemandRules.kt     pure Kotlin: rules data class, NetworkState, desiredState(), JSON codec
model/OnDemandMonitor.kt   network tracking, wake-up arming, evaluation, background activation
  └ OnDemandMonitor.WakeReceiver   (manifest, exported=false)
viewmodel/OnDemandProxy.kt editor binding (Parcelable, like InterfaceProxy)
layout: tunnel_editor_fragment.xml (+card), tunnel_detail_fragment.xml (+card),
        tunnel_list_item.xml (+caption)
```

**Flow**
1. `TunnelManager.onTunnelsLoaded()` (every process start: launcher, boot receiver, wake receiver,
   package-replaced receiver) → load on-demand settings → `OnDemandMonitor.start()`.
2. `start()`: if no tunnel has on-demand enabled, disarm everything and return (zero cost).
   Otherwise register the runtime callback (`NOT_VPN + INTERNET`, plus
   `FLAG_INCLUDE_LOCATION_INFO` on API 31+) and schedule an evaluation.
3. Every callback event re-schedules the evaluation (debounce ~1 s). This conflates rapid switching
   and gives the initial callbacks time to arrive.
4. `evaluate()` (one at a time, under a `Mutex`): compute `N`. Skip if our app is the Always-on
   VPN (§6.6). For each enabled tunnel compute the desired state and call the low-level
   `TunnelManager.setTunnelState()` if it differs. Report errors with a rate-limited toast (same
   mechanism as `IntentReceiver`). Then **arm wake-ups** (§6.2).
5. `WakeReceiver.onReceive` → `goAsync()` → make sure tunnels are loaded and the monitor started →
   await the next evaluation (timeout ~20 s) → `finish()`.
6. Manual toggles go through `ObservableTunnel.setStateAsync()` with the §2 semantics.
   `IntentReceiver` switches from `manager.setTunnelState` to `tunnel.setStateAsync` (identical
   for tunnels without rules). `KernelModuleEnablerPreference` switches to the low-level call so
   that changing backend doesn't disable on-demand. `restoreState()` skips on-demand-enabled
   tunnels, whose state the monitor decides.

---

## 6. The hard problems

### 6.1 Background SSID access across API levels
| API | Requirement to read the connected SSID | Our handling |
|---|---|---|
| 24–26 | `ACCESS_WIFI_STATE` | nothing to ask |
| 27–28 | + fine **or** coarse location, location services on | request `ACCESS_FINE_LOCATION` |
| 29–30 | + **fine** location; in background also `ACCESS_BACKGROUND_LOCATION` | foreground dialog, then a second rationale for "Allow all the time" (on 30 the system sends the user to Settings) |
| 31+ | as 29, request FINE+COARSE together, user must keep "Precise" | same, plus warn if only approximate is granted |

Source of the SSID: on API 31+ it is `WifiInfo` from the runtime callback (`FLAG_INCLUDE_LOCATION_INFO`).
`WifiManager.getConnectionInfo()` is deprecated there. On API ≤ 30 it is `WifiManager.connectionInfo`
at evaluation time. The quotes are stripped, and `<unknown ssid>` becomes `null`.
Permission is requested **only** when Only/Except SSIDs is chosen. "Any SSID", Wi-Fi-only
and mobile-only rules need no location at all.

### 6.2 Detecting network changes with no tunnel up, without a service
Options considered:
- (a) **Foreground service** holding a `NetworkCallback`, the WG Tunnel app's approach. It is
  reliable and keeps the process at FGS priority (network allowed in Doze, `startService` allowed).
  But it brings a permanent notification, `POST_NOTIFICATIONS`, and an Android 14 FGS type
  (`specialUse`, which needs a Play declaration). That is a big footprint for an app with no
  notifications today, and it is what you asked to avoid.
- (b) Legacy `CONNECTIVITY_ACTION`: not delivered to manifest receivers since API 24.
- (c) JobScheduler/WorkManager network constraints: deferred by Doze and standby buckets
  (minutes), so the latency is bad.
- (d) **Chosen: runtime callback while alive + one-shot PendingIntent wake-ups while dead.**

Wake-up requests (non-VPN, `INTERNET`, `FOREGROUND` on 28+):
- **W-WIFI**: `TRANSPORT_WIFI`. It fires when any Wi-Fi connects.
- **W-OTHER**: `TRANSPORT_CELLULAR | ETHERNET | BLUETOOTH`. It fires when mobile/ethernet comes up
  *or becomes foreground*, which is what happens when Wi-Fi drops while mobile data is kept alive in the background.

**Arming rule**: after each evaluation, arm a wake-up **only if no current network satisfies
it**. Otherwise it would fire immediately, which risks a broadcast loop, and it would be useless.
Each wake-up has **two PendingIntent slots** (distinct `data` URIs). We always arm the slot that
did not just fire, so the 5 s delayed release can't kill the new registration. Disarm unregisters
both slots. That makes at most 2 live registrations, versus a per-UID limit of 100.

Coverage when the process is dead:

| Transition | Caught by |
|---|---|
| mobile → any Wi-Fi | W-WIFI ✓ |
| Wi-Fi → mobile (API 28+) | W-OTHER ✓ |
| Wi-Fi → mobile (API 24–27, mobile data kept up in background) | ✗ (that network can't be armed for; caught at the next event) |
| Wi-Fi A → Wi-Fi B with no mobile data at all | ✗ if the process is dead. A GoBackend tunnel that is *up* keeps the process alive, so the runtime callback covers it |
| airplane mode off | W-WIFI / W-OTHER ✓ |
| reboot | `BOOT_COMPLETED` (existing receiver; made to await the evaluation) ✓ |
| app update | existing `MY_PACKAGE_REPLACED` receiver starts the process ✓ |
| user force-stops the app | ✗ until the app is opened again (Android cancels the PendingIntents). Documented |

**Your scenario**: at home, rules say DOWN and W-OTHER is armed. Leaving home, Wi-Fi drops,
mobile becomes foreground, W-OTHER fires, the tunnel comes UP, and the VPN binding keeps the
process alive. From then on the runtime callback sees café Wi-Fi (stays UP) and home Wi-Fi
(goes DOWN). If one-shot wake-ups turn out unreliable on One UI in Phase 4, the fallback is (a)
behind an opt-in.

### 6.3 Starting the tunnel from the background (Android 8 / 12+)
- GoBackend's `context.startService(VpnService)` throws `IllegalStateException` from a
  broadcast receiver on API 26+ when the app is idle. Today the Tasker intents hit this too,
  unless the app is battery-unrestricted.
- Android 12+ FGS start limits **don't apply**: `GoBackend.VpnService` is never a foreground
  service. Once `establish()` succeeds, the *system* binds it as one.
- **Chosen (decision 2026-12-08)**: fix it in the `tunnel` library as a stand-alone first
  patch, `tunnel: ...`. GoBackend keeps calling `startService()`, and **only if that throws
  `IllegalStateException`** (background start not allowed, API 26+) does it fall back to
  `bindService(VpnService, BIND_AUTO_CREATE)`. That creates the service. GoBackend then waits
  for `onCreate` as before and drops its own binding once bringing the tunnel up has finished,
  whether it succeeded or failed. After `establish()` the system holds its own binding
  (`BIND_AUTO_CREATE | BIND_FOREGROUND_SERVICE`). The system unbinds on revoke and when the tun
  interface disappears (`Vpn.java`), so a bind-created service is destroyed at the same moments
  a started one is today, and `onDestroy()` cleanup runs unchanged.
  - Safe for embedders: foreground callers take exactly the old path. Callers that used to get an
    exception now get a working tunnel. There are no API, manifest or lifecycle changes for the
    started-service case, and Always-on detection (`onStartCommand`) is untouched.
  - It fixes the existing remote-control intents (Tasker) failing while the app is in the
    background, independently of on-demand.

### 6.4 Samsung / One UI battery management, Doze
- Wake-ups are held by `system_server`, so killing our process doesn't lose them. Force stop does
  (see above).
- Risks: "Sleeping/Deep sleeping apps" can block broadcasts to the app. Doze or the restricted
  bucket can block our UID's network while the receiver runs, so **endpoint DNS
  resolution can fail** before `establish()`. That matters for dynamic-DNS endpoints.
- Mitigation: a one-line hint in the on-demand card, shown only when
  `!PowerManager.isIgnoringBatteryOptimizations()`: "For reliable on-demand activation, set battery
  usage to Unrestricted", with a button to `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`. We
  don't request `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (Play policy). Failures are toasted and
  retried at the next network event. Phase 4 tests this on your S25+ with screen off.

### 6.5 Kernel backend vs GoBackend
- Kernel (`WgQuickBackend`): no `VpnService` and no consent, so no bind trick is needed. Activation is
  `su wg-quick up`. No VPN binding keeps the process alive while the tunnel is up, so the gap
  in §6.2 (Wi-Fi A → B with the process dead) applies in both directions. With "multiple tunnels"
  on, every on-demand tunnel is evaluated independently and nothing is disabled on others.
- GoBackend: needs `VpnService.prepare()` consent, which the switch already obtains when the user
  enables on-demand. If consent is later lost (another VPN app was prepared), on-demand can't
  start the tunnel. It toasts "VPN permission not granted" and keeps trying at later network events.
  **Note:** `prepare()` silently takes the VPN slot from another *pre-consented* VPN app.
  That will matter when testing next to your normal WireGuard app (Phase 4).

### 6.6 Always-on VPN and multiple tunnels
- **Our app is the Always-on VPN** (API 29+, `backend.isAlwaysOn()`, treated as false if the
  service isn't running): on-demand **pauses**, meaning no automatic up/down, logged. Otherwise "Block
  connections without VPN" plus an on-demand DOWN at home would cut all connectivity, and the
  system's Always-on restarts would fight our rules. The editor card notes this. On API 24–28 the
  API doesn't exist, so it degrades to "no pause".
- **Another app is Always-on** (e.g. your normal WireGuard app): `prepare()` returns an intent,
  activation fails with a rate-limited toast, and nothing else happens.
- **Multiple tunnels**: on single-tunnel backends at most one tunnel has on-demand enabled.
  Enabling it on A disables it on the others, and manually starting B disables it on A (iOS). On-demand
  may replace a manually started tunnel only if the user enabled on-demand *after* starting it,
  which matches iOS. `restoreState()` (boot restore, Always-on callback) skips on-demand tunnels.

---

## 7. Permissions (manifest)

| Permission | Kind | Why |
|---|---|---|
| `ACCESS_NETWORK_STATE` | normal, auto-granted | `registerNetworkCallback` |
| `ACCESS_WIFI_STATE` | normal, auto-granted | SSID on API ≤ 30 |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | runtime, **requested only for SSID rules** | SSID visibility (API 27+) |
| `ACCESS_BACKGROUND_LOCATION` | runtime, **requested only for SSID rules** | SSID while in background (API 29+) |

Rationale text (draft): *"Android only reveals the name of the connected Wi-Fi network to
apps with location permission. WireGuard uses it only to compare the network name with your
on-demand rules. It never reads or stores your location."* For background: *"To apply Wi-Fi
name rules while WireGuard is closed, choose "Allow all the time"."*

The declarations appear in the Play listing for everyone. That is the one visible change for
non-users, and it is raised in the RFC: maintainers may prefer stripping background location from
the `googleplay` flavour, which would hide SSID rules there.

---

## 8. Edge cases (handled or documented)
- Location permission denied or revoked, location services off, or "approximate" only: the SSID is unknown,
  so a list never matches (fails safe for Except). The editor and detail show a warning with a Grant /
  Location-settings button. The runtime callback re-registers when the app resumes, so a grant
  takes effect.
- No network (airplane mode): no change. Tunnel down: no on-demand action takes place.
- Hidden SSIDs and non-UTF-8 SSIDs: compared as `WifiInfo` gives them after unquoting. Case-sensitive (like iOS).
- Captive portal or "no internet" Wi-Fi: counts as Wi-Fi (iOS uses interface-type semantics).
- Rapid switching: the 1 s debounce plus the evaluation mutex mean the final state always reflects the latest network.
- Errors: rate-limited toast (identical message at most once per 60 s), logged with tag
  `WireGuard/OnDemandMonitor`.
- Tunnel renamed or deleted while on-demand is enabled: settings move or are removed. Deleting the
  enabled tunnel disarms everything if it was the last one.
- Config import, zip export and QR: unaffected (rules are not part of `.conf`).
- TV: no editor, so rules can't exist there and nothing changes.
- Backend switch (kernel ↔ Go): on-demand stays enabled and is re-evaluated after the restart.

## 9. Tests
- New `ui/src/test` (JUnit 4, `testImplementation(libs.junit)`, already in the catalog):
  - `OnDemandRulesTest`: every cell of the §3 table, SSID normalisation (blank/duplicate),
    the empty Only/Except list → Any, and unknown SSID.
  - `OnDemandStateTest`: network classification (Wi-Fi beats other, FOREGROUND filtering on
    28+, VPN networks ignored) and the arming decision ("don't arm what matches"), done
    on plain data classes so there are no Android dependencies.
- JSON codec and Android glue: covered by the device checklist in Phase 4.

## 10. Commit breakdown (each builds on its own)
0. `tunnel: bind to VpnService if it cannot be started from the background`:
   stand-alone fix (§6.3), useful even if on-demand is declined.
1. `ui: add on-demand rules model`: pure model, evaluation, JSON codec, unit tests, junit dep.
2. `ui: store on-demand settings per tunnel`: DataStore keys, `ObservableTunnel` properties,
   load, rename and delete in `TunnelManager`.
3. `ui: activate on-demand tunnels on network changes`: `OnDemandMonitor` (runtime callback,
   wake-ups, evaluation, background VpnService bind, Always-on pause), receiver,
   `ACCESS_NETWORK_STATE`/`ACCESS_WIFI_STATE`, boot hook. (No UI-side bind is needed:
   commit 0 handles background starts.)
4. `ui: make tunnel toggles aware of on-demand`: iOS manual-toggle semantics, intents, tile,
   `restoreState`, backend switch, list/detail switch binding and caption.
5. `ui: add on-demand section to tunnel editor`: card, `OnDemandProxy`, save semantics.
6. `ui: request location permission for SSID rules`: location permissions, rationale dialogs,
   "Add connected: …", warnings.
7. `ui: show on-demand rules in tunnel details`.
8. ~~`ui: suggest unrestricted battery usage for on-demand`~~: **deferred** until after
   Phase 4 testing (decision 7).

All strings go in `ui/src/main/res/values/strings.xml` only (plurals included). Each commit message
ends with the single `Assisted-by:` trailer (see open question 5).

## 11. Decisions (agreed 2026-12-08)
1. **Background approach**: event-driven wake-ups. The foreground service is only a fallback if
   Phase 4 shows wake-ups are unreliable on One UI.
2. **Label**: "Mobile data".
3. **Switch**: iOS-style (ON while on-demand is enabled), "On-demand" caption, no yellow tint.
4. **SSID input**: a text field with one name per line, plus an "Add connected: <name>" button.
5. **Trailer**: commits carry `Assisted-by: Claude`. In Phase 5 a `sed` over the `.patch` files adds
   the model id (`Assisted-by: Claude:<model id>`, kernel format).
6. **Branches**: `on-demand` (the series), `on-demand-ci` (series + one CI commit),
   `on-demand-notes` (this document; not part of the series).
7. **Battery hint**: deferred until after testing.
8. **Background-start fix**: its own first patch with a `tunnel:` prefix, written to stand alone (§6.3).
9. **Phase 4 checklist** also covers Samsung sleeping / deep sleeping apps: how to check, how
   to exclude, and a test after the app hasn't been opened for several days.

## 12. Implementation notes (Phase 2, 2026-12-08)

The series is on branch `on-demand` (9 commits on `e7b3a3c`; the 9th, for the Google Play build, was added in Phase 3). Where it differs from the design above:

- **JSON codec** lives in commit 2 (storage), not commit 1, so commit 1 stays free of Android
  classes and fully unit-tested (14 JUnit tests: every cell of the §3 table, normalisation,
  network classification, SSID parsing and unquoting).
- **Filtering** (NOT_VPN, INTERNET, FOREGROUND on 28+, Wi-Fi vs cellular/Ethernet/Bluetooth) is
  done by the `NetworkRequest` itself, so the runtime callback only ever sees networks that the
  wake-ups would match. Other transports (USB, Thread, satellite) are ignored.
- **Wake-up loop guard**: before Android 9, PendingIntent listens are not restricted to
  FOREGROUND networks (`pendingListenForNetwork` doesn't add it; callback listens do), so a
  wake-up can match a background network that the callback never reports. A wake-up that fires
  while the callback doesn't see a matching network is *suppressed* (not re-armed) until the
  callback sees one. At most one extra wake per network event, never a loop.
- **Location info**: `FLAG_INCLUDE_LOCATION_INFO` (31+) and `WifiManager.getConnectionInfo()`
  (≤30) are only used when an enabled tunnel has SSID rules, so non-SSID users never touch
  location. SSIDs are never logged (logs are shared in bug reports).
- **Manual toggles vs evaluation**: `switchTunnel()` runs under the monitor's evaluation mutex,
  so the user and on-demand never call the backend at the same time.
- **Always-on pause**: turning on a tunnel with rules while paused brings it up directly; the
  "paused" note is shown in the detail card (not the editor). `restoreState()` skips on-demand
  tunnels only when not paused.
- **Turning on B with rules** on a single-tunnel backend brings A down explicitly (iOS: enabling
  B's configuration disables A's), since on-demand may decide not to bring B up.
- **Turning on a rules tunnel without VPN consent** throws VPN_NOT_AUTHORIZED, so the Quick
  Settings tile falls back to `TunnelToggleActivity` for the consent dialog.
- **Permissions**: `ACCESS_WIFI_STATE` has `maxSdkVersion="30"`; location hardware features are
  declared `required="false"` (lint `PermissionImpliesUnsupportedHardware`; keeps the app
  available on devices without GPS).
- **Process start with no on-demand tunnels**: no binder calls at all. Wake-ups whose state is
  unknown are left alone; a stray one (on-demand disabled while the process died) disarms
  everything when it fires.
- **Lint**: the 5 lint errors on `lintDebug` are pre-existing (QuickTile*, Application,
  SnackbarUpdateShower); the series adds none, and only MissingTranslation warnings for its
  new strings (expected: Crowdin).

## 13. Notes for the cover letter

### Google Play and background location

Google Play only accepts updates of an app that declares `ACCESS_BACKGROUND_LOCATION` once a
"Location permissions" declaration has been approved in the Play Console (App content >
Sensitive app permissions). That burden would fall on the maintainers, so the series offers two
options:

- **Keep SSID rules on Play (drop patch 9).** The maintainers file the declaration for one
  feature, "on-demand activation by Wi-Fi network name". Play wants background location to be
  core functionality with a significant user benefit, and says "whenever possible" to use
  foreground location; whether a VPN's per-SSID activation qualifies is the reviewer's call
  (the Play pages say nothing about VPNs or SSIDs). The declaration needs a video (30 s or less
  recommended) showing the feature activating from the background, the in-app disclosure and
  the runtime prompt; a privacy policy that covers location, in the app and on the store
  listing; and a new declaration whenever the feature changes. The disclosure in patch 7 is
  written to Play's prominent disclosure rules: it says "location data", "even when the app is
  closed or not in use", names the one feature that uses it, says the data stays on the device
  and is never stored or shared, and comes right before each runtime request (foreground, then
  background on Android 10+). Only its Continue button leads to the request; Cancel, Back or
  tapping outside asks for nothing.
- **Leave SSID rules out of the Play build (apply patch 9).** The googleplay build removes
  `ACCESS_BACKGROUND_LOCATION`, `ACCESS_FINE_LOCATION` and `ACCESS_COARSE_LOCATION` with
  `tools:node="remove"`, as it already does for `REQUEST_INSTALL_PACKAGES`, and hides the SSID
  choices. Mobile data and Wi-Fi rules keep working (they need no location). SSID rules saved
  by another build of the same package (the standalone APK) apply to any Wi-Fi network there,
  which keeps the tunnel up rather than down, and stay stored until the tunnel is edited. No
  declaration, video or location wording in the privacy policy is needed. Other builds keep
  SSID rules.

### Remote-control intents now follow the switch

`SET_TUNNEL_UP` and `SET_TUNNEL_DOWN` go through the same path as the switch and the Quick
Settings tile, with the iOS semantics. External apps (Tasker and the like) rely on these
intents, so this is a visible change, although only for tunnels that use on-demand:

- `SET_TUNNEL_DOWN` on a tunnel with on-demand rules disables on-demand and brings it down; it
  stays down until it is turned on again.
- `SET_TUNNEL_UP` on a tunnel with rules enables on-demand, which then brings it up only if the
  current network matches the rules (e.g. not on an excluded home Wi-Fi). It no longer forces
  the tunnel up, unless on-demand is paused because WireGuard is the Always-on VPN.
- On backends that run one tunnel at a time (GoBackend, or kernel without "multiple tunnels"),
  `SET_TUNNEL_UP` on any tunnel disables on-demand on the other tunnels, so that on-demand does
  not bring them back.
- Tunnels without rules, and users who never set rules, see no change (apart from patch 1
  making the intents work while the app is in the background).

Question for the maintainers: keep this, make the intents act only on the tunnel state and
leave on-demand as it is (on-demand may then undo them at the next network change), or add
separate actions for on-demand?

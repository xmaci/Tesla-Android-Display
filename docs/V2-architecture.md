# TeslaDroid v2 — architecture

| Part | Files | What it does |
|---|---|---|
| Session state machine | `session/Machine.kt` | IDLE → STARTING → WAITING → STREAMING → STOPPING. Every start/stop (button, notification, Bluetooth, no viewer, Bluetooth gone) is an event; the machine answers with actions. Unit-tested (`MachineTest`). |
| Session service | `session/SessionService.kt` | Runs the actions on one thread: licence, helper, hotspot, VPN, server; tear-down in reverse. Car page messages, the car screen, stats every 2 s. |
| Helper | `helper/*` | `app_process` as the shell user, 127.0.0.1:7790, token. Virtual display (`Screen`), input, hotspot (`Hotspot`, `SoftAp`), tasks. Same class name / port / token as v1, so a running v1 helper upgrades itself to v2. |
| Journal | `helper/Journal.kt` | Every phone setting the helper changes (picture-in-picture, brightness, hotspot band/security) is written with its old value BEFORE the change and put back on Stop, on screen close and at the next helper start after a crash or reboot. Also cleans up v1 leftovers. |
| Protocols | `core/Proto.kt` | App ↔ helper and phone ↔ car page in one place, with versions (helper v100+, page protocol 2). |
| Car profile | `core/CarProfile.kt` | MCU1 (QtCarBrowser): 2.4 GHz, ≤20 fps paced by the page's load reports, size Minimal/Light/Medium. Chromium (Intel/Ryzen): 5 GHz, 30 fps, Light/Medium/Full. The car kind is remembered for the next hotspot start. |
| Picture | `car/Picture.kt` | Frames from the helper → JPEG → `/mjpeg` (multipart) for an `<img>`. V4 adds H.264 for Chromium cars only. |
| Car page | `web/car/` | ES5 (MCU1). Dock (◀ ● ■ ⚙ + favourite/recent apps, clock, battery), app menu with search (shown by itself when nothing is open), recents, settings, touch + two fingers, reconnect watchdog, stuck-picture watchdog, reload on app update. |
| Black box | `core/BlackBox.kt` | Last 30 min of phone, helper and page events; report to Downloads (phone button or ⚙ → Report in the car). |

## Protocol (page ↔ phone, WebSocket /ws)
Page → phone: `hello 2 <w> <h> <dpr> <size> <scale> <fit> <ua>`, `area <w> <h> <size> <scale> <fit>`,
`t <d|m|u> <x> <y>` (0..1), `mt <pd|m|pu> <idx> <x0> <y0> <x1> <y1>`, `k <back|home|recents>`, `launch <pkg/cls>`,
`load <ms>`, `lg <text>`, `p`, `report`.
Phone → page: `ver <version>`, `top <pkg|->`, `st <json>` (every 2 s, also the heartbeat), `apps`, `note <text>`.

## Stages
V0 base · **V1 core (this build)** · V2 conveniences · V3 notifications, music · V4 H.264 + sound (Intel/Ryzen) · V5 service.

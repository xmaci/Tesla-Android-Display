# V1 test in the car (2.0.0-alpha2)

Phones: Pixel 7 (Android 17), Pixel 10 Pro (Android 16). Cars: Model S MCU1 (must), Intel/Ryzen.
After each test: ⚙ → 📋 Report in the car, or 📋 Report in the app, and send the file.

## Install
- [ ] Installs over 1.0.0-alphaN / 0.x (same key), content below the status bar.
- [ ] Only steps still to do are listed (notifications, developer options, Wi‑Fi, pairing, helper, VPN, background,
      licence if expired, Tesla Bluetooth and first time in the car optional); each disappears once done.
- [ ] «Перевірити роздачу»: hotspot on for a few seconds, off again; step shows ✓ name · 2,4 GHz · WPA2 (More shows it too).
- [ ] Developer options off → the step comes back; Start stays grey until the required steps are done.
- [ ] Old helper (v32) upgrades itself to v100 after install (step 2 shows "працює v100") — no Wi‑Fi needed.
- [ ] No helper running: Wireless debugging on → step 2 "Запустити" → v100.

## Start / stop
- [ ] ▶ Start: hotspot on (MCU1: 2.4 GHz), status "Чекаю на машину".
- [ ] Car opens `http://7.7.7.8.sslip.io:7777/` → app menu appears by itself (nothing open yet).
- [ ] ■ Stop (app and notification): hotspot off (if TeslaDroid turned it on), notification gone, hotspot band back as before.
- [ ] Bluetooth: car connects → starts by itself; car Bluetooth off → stops after 30 s; back within 30 s → keeps running.
- [ ] No car page for 5 min → stops.

## Car screen
- [ ] Open Waze from the menu: picture, touch, scroll, pinch with two fingers.
- [ ] ◀ back, ● menu, ■ recent apps, dock icons open apps.
- [ ] Close the last app with ◀ → menu appears.
- [ ] YouTube full screen: picture does not turn sideways; video does not jump to the phone (picture-in-picture off).
- [ ] ⚙ → size Minimal/Light/Medium (MCU1), scale S/M/L, Fill/1:1, dock position: each applies.
- [ ] Phone locked with the power key: the car picture keeps going; unlocking brings brightness back.
- [ ] Car Wi‑Fi drop / car sleeps: the page reconnects by itself.
- [ ] Phone app updated while the page is open: page reloads itself.

## Known limits of V1
- No notifications/music panel (V3), no H.264/sound (V4), no trip settings (mute, animations) yet (V2).
- Secure apps (banks, Reserve+) show black: Android forbids capturing them.

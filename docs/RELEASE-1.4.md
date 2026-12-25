# 675Link 1.4

Android Auto on the CFMoto 675 TFT — and other Carbit / MotoPlay dashes — built on
[OpenCfMoto](https://github.com/zanderp/open-cfmoto).

**Install:** download `675Link-v1.4.apk` below, open it, and allow the install. It updates an earlier
675Link in place (your bikes and settings stay).

## New

- **Rain radar (phone only)** — tap **Rain radar** on the home screen to see the rain around you. The
  last 2 hours play in a loop, in 30-minute steps, and end on **Now**, an estimate that moves the newest image forward to the
  present. Press stop to stay on it. Search a place, or
  press and hold the map, to see if it is raining there. A colour guide shows how heavy
  the rain is, and the next four hours show the temperature and chance of rain (forecast by
  [Open-Meteo](https://open-meteo.com/)). Radar data by
  [RainViewer](https://www.rainviewer.com/). New images come about every 10 minutes and run
  late in Malaysia; the times shown are corrected to line up with Rain Alarm. **Open Rain Alarm map** opens another
  live radar in your browser.
  Rain also shows on the trip map; turn it off in the **Map / GPX** settings.
- **Highway cameras** — tap **CCTV** on the home screen and pick a Malaysian highway to see its latest
  camera photos, from [Jalanow](https://www.jalanow.com/). Some photos can be hours old, so check the
  time on each one.
- **Share a ride as a picture** — tap **Share** on a trip, or **Share day** for the whole day. Put your
  stats and route on your own photo, a dark card or a transparent sticker, pick a layout, then save,
  copy or share it.
- **Group intercom (experimental)** — talk to nearby riders phone to phone over Bluetooth and Wi‑Fi, no internet
  needed. Open **Intercom** in the bottom bar.
- **ZXMOTO tab (experimental)** — finds a ZXMOTO / EYLink dash by Bluetooth and reads EYLink QR codes.
- **Zontes 368 and Perodua Bezza photos** — tap the bike or car photo on the home screen to change it.
- **Log history** — sharing a log now includes earlier sessions, not only the current one.

## Fixed

- Dashes that need the phone's hotspot and also print a Wi‑Fi name and password in their QR now use
  those details.
- Car mode: Android now matches the Perodua Myvi's USB connection to 675Link.

## Known issues

- Highway cameras are not an official feed, so they can change or stop at any time.
- ZXMOTO: connecting to the dash is not confirmed yet.
- Rain radar needs internet. Very light rain over the sea can be hard to see.
- Car mode: touch accuracy and response time on the car screen are still being tuned.

## Reminder for Android Auto 17.4+

Start the head unit server before riding (Android Auto → tap Version ~10× once → ⋮ → **Start head unit
server**) and stop it after. The home screen's **3 Head unit** tile guides you.

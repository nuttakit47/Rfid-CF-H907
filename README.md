# Rfid-CF-H907

Android app for the Chafon CF-H907 UHF handheld (Android 10, model X6).
Same rules as the Pi web app (TPKGeTsy/RFID): labels are written as ASCII
in the EPC, a copy number byte keeps the 2 tags of a pair distinct.

## Get the APK
Releases -> newest "Build N" -> `rfid-h907-N.apk` -> install.
(GitHub Actions builds it on every push; no local Android tools needed.)

## Tabs
- **สแกน** - tags shown as text, pairs grouped as one value, export CSV.
- **ตรวจสอบ** - load a list (.xlsx/.csv/paste), N tags per value:
  complete / missing tags / not found / too many / not in list, latest tag
  big on top, list follows it, export CSV.
- **เขียน** - write a list, N tags per value, auto: hold blank tags near the
  head; writes only blank tags, refuses when too many blanks are in range,
  waits for the finished pair to be moved away; progress kept; export CSV.
- **รีเซ็ต** - random EPC onto tags (default: only tags holding text).
- **ตั้งค่า** - read power (scan/verify) and write power (write/reset).

The side trigger starts/stops the current tab.

## Module access
`app/libs/vendor-uhf.jar` + `app/src/main/jniLibs` come from the device's own
RFID app (`com.pda.uhf_g`): `UHFRManager` powers the module (5 V rail via
`libdevapi`), opens `/dev/ttyMT1` and detects the module type
(GX / Silion R2000-E710 at 115200 or 921600 / RD). Write = `writeTagEPCByFilter`
(EPC filter on the old EPC), after which the filter is cleared.

# Rfid-CF-H907

Android app for the Chafon CF-H907 UHF handheld (Android 10), built by
GitHub Actions (no local Android tools needed).

## Get the APK
Repo page -> **Releases** -> newest "Build N" -> tap `rfid-h907-N.apk` -> install
(allow "install unknown apps" for the browser/file manager when asked).

## Current stage: H907 Probe (0.1)
Finds out how the built-in UHF module is reached:
1. **Apps + export APK** - lists RFID apps and copies their APK to `Download/`
   (the vendor demo app contains the real CF-H907 SDK).
2. **Probe ports** - opens each serial port at common bauds and sends
   "reader info" in the old UHFReader288 protocol and "device info" in the
   newer CF SDK protocol (`app/libs/cf-sdk-v1.0.0.aar`, from the MIT
   licensed `chafon_h103_rfid` plugin).
3. **Power on + probe** - writes `1` to writable UHF power/enable nodes, probes again.
4. **Save report** -> `Download/rfid_probe_report.txt`.

Close the vendor RFID app before probing.

# Car Switch

A small Android app for keeping a profile for each car you drive: its paired Bluetooth
device, the Android Auto settings you like for it, and notes. It tells you which car just
connected and keeps track of the active car.

## What it can and can't do

Android does not give third-party apps access to Android Auto's settings, and it does not
let apps pair, unpair or connect Bluetooth devices. So Car Switch does not change those
for you. What it does:

- **Car profiles**: add, edit and delete cars. Each car links to one paired Bluetooth device.
- **Automatic recognition**: when a saved car's Bluetooth device connects, that car becomes
  the active car and a notification shows its Android Auto checklist. This is best-effort:
  Android and phone makers limit background work, so test it with your car.
- **Connected status**: shows which saved car is connected right now (audio/hands-free profiles).
- **Shortcuts**: opens Bluetooth settings and the Android Auto app page in one tap.

CarPlay is Apple's system and only works on iPhones, so this app can't manage your wife's car.

## Build

1. Open the `car-switch` folder in Android Studio (Ladybug or newer), or run `./gradlew assembleDebug`.
2. Install `app/build/outputs/apk/debug/app-debug.apk` on your phone.
3. Open the app, grant Bluetooth and notification permission, then tap **Add car**.

The project targets Android 9 (API 28) and up, compiled against API 35.

**Status:** the source has not been compiled or run on a device yet. The build environment used
to write it could not reach Google's Android Maven repository. Run the build once and report
any errors.

## Notes

- Permissions: `BLUETOOTH_CONNECT` (read paired and connected devices), `POST_NOTIFICATIONS`.
  Nothing is uploaded; all car profiles stay on the phone.
- Adding a car requires it to be paired in Android's Bluetooth settings first.

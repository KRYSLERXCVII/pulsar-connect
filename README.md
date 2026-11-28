# Pulsar Connect

Independent Android companion app for testing phone-to-cluster features with a Bajaj Pulsar N250.

## Included in the current test build

- BLE scanning with classic Bluetooth name enrichment and device classification.
- GATT connection, service/characteristic discovery, read operations and notification/indication monitoring.
- Dedicated connected-device foreground service to keep the BLE session alive while the app is backgrounded.
- Automatic reconnect attempts to the last selected motorcycle.
- Google Maps notification parsing: maneuver, step distance, route distance when exposed, ETA and roundabout exit.
- OTC turn-by-turn frame streaming and navigation stop frame.
- Phone notification integration for WhatsApp, supported SMS apps, incoming/ongoing calls and missed calls.
- OTC display packets for WhatsApp/SMS alerts, call state/general status and missed-call records when the matching writable characteristic and BLE MTU are available.
- Media-session metadata and play/pause/previous/next controls from the app UI.
- Handlebar media gestures (short press = play/pause; long-press/reject counter = next; short-then-long sequence = previous) when the OTC button characteristic is readable; notification mode is also supported.
- Optional phone-state monitoring and handlebar call answer/end actions after the user grants Android's Phone State and Answer Phone Calls permissions.
- Live GATT diagnostics, including read values and notification payloads for media, handlebar, status and call-related characteristics when the cluster exposes them.
- Standard BLE Battery Service level decoding when the bike exposes it.

## Important compatibility notes

The UUIDs and OTC packet formats are based on public reverse-engineered research, not an official Bajaj developer specification. The N250 hardware/firmware profile must be checked against the GATT report from the physical bike. Features are capability-gated: if the corresponding characteristic is absent, not writable/readable, or the negotiated MTU is too small, the app skips that packet.

The app does **not** write to unknown characteristics or vehicle-control systems. Handlebar-control notifications are shown as raw diagnostic data until the exact frame meanings are validated. Handlebar call answer/end actions are opt-in and require Android's explicit Phone State and Answer Phone Calls permissions. The app does not initiate calls automatically from notifications. It does not operate ECU, ABS, traction control, immobilizer or other vehicle functions.

Google Maps and phone notifications depend on Android Notification Access. Media-session controls also require Notification Access and an active media session. Notification content is processed locally by the app.

## First setup

1. Install the debug APK on the Android phone.
2. Grant Nearby Devices/Bluetooth permissions.
3. Enable Notification Access for Pulsar Connect in Android settings.
4. Turn on the motorcycle and keep it stationary.
5. Scan for devices and connect to the N250.
6. Leave the app open for the first test so the status and GATT diagnostics are visible.
7. Start a Google Maps route, play audio, and trigger test WhatsApp/SMS/call notifications.

## One-pass hardware test

Follow [the full test checklist](docs/ONE_PASS_TEST_PLAN.md). Record which features appear on the phone and on the cluster. A successful APK build confirms compilation only; it does not prove the motorcycle firmware accepts every reverse-engineered packet.

## Build

GitHub Actions builds the debug APK on pushes to `main` and on manual workflow dispatch. Open the Actions tab, select the latest successful **Android Debug APK** run, then download the `pulsar-connect-debug` artifact and extract the APK.

## Project

- Package: `dev.pulsarconnect`
- Kotlin + Jetpack Compose
- Minimum Android: API 26
- Compile/target SDK: 35
- Java: 17

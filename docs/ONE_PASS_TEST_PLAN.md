# Pulsar Connect — one-pass test checklist

Run the first test with the motorcycle stationary, outdoors or in a ventilated area, and the phone mounted/positioned safely. Do not test while riding. Keep the original Bajaj Ride Connect app available for comparison, but avoid having both apps connected to the bike at the same time.

## A. Android setup

- [ ] Install the latest successful debug APK.
- [ ] Grant Nearby Devices/Bluetooth permissions.
- [ ] Enable Notification Access for Pulsar Connect.
- [ ] Open Spotify / YouTube Music / another media player and start playback.
- [ ] Confirm the app shows the active track and media controls.

## B. BLE and connection

- [ ] Turn the bike on.
- [ ] Scan and connect to the N250 device.
- [ ] Confirm the app reports connected/GATT monitoring ready.
- [ ] Confirm the GATT diagnostics list includes the OTC service, if this bike firmware exposes it.
- [ ] Confirm MTU negotiation result in the app status.
- [ ] Lock the phone screen for 2–3 minutes, then unlock and confirm the foreground service remains connected.
- [ ] Turn the bike off/on or briefly move out of range; confirm reconnect behavior.

## C. Google Maps

- [ ] Start a route in Google Maps.
- [ ] Confirm the next maneuver appears in Pulsar Connect.
- [ ] Confirm the cluster shows an arrow/maneuver.
- [ ] Confirm step distance updates as the route progresses.
- [ ] Check a roundabout and a route with a left/right turn if practical.
- [ ] End navigation and confirm the cluster navigation overlay clears.

## D. Notifications and calls

- [ ] Send a WhatsApp message from another phone and confirm sender alert on cluster.
- [ ] Send an SMS using the phone's supported default SMS app and confirm sender alert on cluster.
- [ ] Grant the optional Phone State and Answer Phone Calls permissions in Pulsar Connect.
- [ ] Trigger an incoming call and check caller name/general status on cluster.
- [ ] Test handlebar short press to answer and long press to end/reject (only if you deliberately enabled those permissions); otherwise operate the call on the phone.
- [ ] Confirm call state clears after the call ends.
- [ ] Trigger a missed call and check whether the missed-call record appears.
- [ ] Trigger one notification from another app and confirm it appears in the phone activity feed (other apps are not automatically sent to the cluster).

## E. Media

- [ ] Check track title/artist in the app.
- [ ] Test previous, play/pause and next from Pulsar Connect.
- [ ] Test short press for media play/pause.
- [ ] Test long press/reject-counter action for next track.
- [ ] Test short press followed quickly by long press for previous track.
- [ ] If a call is incoming, verify the app detects call-button counter changes but does not answer/reject calls automatically.
- [ ] Check the handlebar-control characteristic data in GATT diagnostics if the controls do not respond.

## F. Bike data / GATT

- [ ] Check whether standard battery level (if exposed) or device information values appear.
- [ ] Check whether media/playlist, handlebar, recent-call, favourite-contact or status characteristics are present.
- [ ] Note which characteristics show READ, NOTIFY, INDICATE or WRITE properties.
- [ ] Save screenshots of the complete GATT report and any live DATA rows.

## Report back

For each test, note **Phone result**, **Cluster result**, and **any error/status message**. If one function fails, share the GATT report screenshot plus the exact step above. Do not send manual data to unknown UUIDs or experiment with vehicle-control characteristics.

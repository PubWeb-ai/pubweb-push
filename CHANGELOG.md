# Changelog

Each platform has its own version. The first public release is iOS 0.2.0 (Swift Package Manager) and Android 0.1.0
(Maven Central, `ai.pubweb:push`); the earlier entry describes a version that was not published.

## iOS

### 0.2.1

- Fixed: when the phone could not save a withdrawn marketing consent (a full disk, for example), the earlier "yes"
  stayed on the device and a later launch could read it back as granted. The library now deletes the old answer at
  once, so a later launch reads "not asked", and tries again every second until the latest answer is saved. The same
  holds for the consent that `PubWeb.reset()` deletes.

### 0.2.0

- The tap on a PubWeb push: `isPubWebNotification`, `notificationOpened` (returns the push's link), the
  `push/interaction` call, and the opens kept in `outbox` until PubWeb answers (at most 7 days).
- A counted open is also recorded as analytics' `notification_open` with the push's `c` and `d`.
- The package's own privacy manifest (Device ID, Product Interaction, Coarse Location; no required-reason API).
- `Package.swift` at the repository root; depends on PubWeb Analytics 0.4.0 or later.

### 0.1.0

- Register and unregister: `configure`, `setPushToken`, `requestPushPermission(provisional:)`,
  `setPushMarketingConsent`, `pushOptOut`, `pushOptIn`, `installId`, `status`.

## Android

### 0.2.1

**Security**

- Fixed: a made-up tap could count as an open and return a link (CWE-940, CWE-926). The Activity a tap opens is usually
  exported, so any app on the phone could start it with the extras of a PubWeb tap: `notificationOpened` counted that
  open and returned its link, which the app might open. Each notification the library draws now carries a proof of its
  push's values, an HMAC-SHA256 with a key of 32 random bytes the library makes on the device at the first notification
  it draws (`tap_key`, in `noBackupFilesDir`, never in backups, never sent). `notificationOpened` counts and returns a
  link, and `isPubWebNotification(intent)` answers true, only when the proof matches (compared in constant time); for
  any other Intent they count nothing and return null and false. The proof needs no state per notification, so a tap
  still counts after the process that drew it ended, and on a restored Activity.
- The link is the campaign's: the README now says to check its host against the app's own list before opening it in a
  WebView or the app's own navigation.
- A notification that 0.2.0 drew before the update has no proof: its tap opens the app and counts nothing.

### 0.2.0

- The library draws every PubWeb notification itself: `PubWebPush.handle(context, message)` from the app's own
  `FirebaseMessagingService`, or `PubWebMessagingService`, which now calls it. It draws on `Options.channelId` when that
  channel exists, otherwise on its own channel `pubweb_push` (importance default, named by the string resource
  `pubweb_push_channel_name`, made at the first push it draws), with `Options.smallIcon` and `Options.color`. It draws
  nothing while `PubWeb.optOut()` or `pushOptOut()` is in force, also in a process started only for the push, nor while
  notifications are not allowed; a message that is not PubWeb's is left to the app (`handle` returns false).
- The tap on a PubWeb notification: `notificationOpened(context, intent)` returns the push's link and counts the open
  once, through the `push/interaction` call, with the opens kept in `outbox` until PubWeb answers (at most 7 days), as
  on iOS. `isPubWebNotification(message)` and `isPubWebNotification(intent)`.
- A counted open is also recorded as analytics' `notification_open` with the push's `c` and `d`, through the bridge
  call of PubWeb Analytics for Android 0.3.0 (level 2).
- Depends on PubWeb Analytics 0.3.0 (it runs with 0.2.0, which an app would have to force, minus that event) and the
  app's own `firebase-messaging` 25.1.0 or later. The register is unchanged: the FID when the app turned FIDs on, the
  registration token otherwise.

### 0.1.1

- Fixed: when the phone could not save a withdrawn marketing consent (a full disk, for example), the earlier "yes"
  stayed on the device and a later launch could read it back as granted. The library now deletes the old answer at
  once, so a later launch reads "not asked", and tries again every second until the latest answer is saved. The same
  holds for the consent that `PubWeb.reset()` deletes.

### 0.1.0

- Register and unregister with the app's own Firebase (`firebase-messaging` 25.1.0 or later): `configure`,
  `onNewToken`, `onRegistered`, `PubWebMessagingService`, `requestPushPermission`, `setPushMarketingConsent`,
  `pushOptOut`, `pushOptIn`, `installId`, `status`.
- Sending to Android devices from the PubWeb panel, drawing notifications and counting opens come in a later release.
- Published on Maven Central as `ai.pubweb:push`, depending on `ai.pubweb:analytics`.

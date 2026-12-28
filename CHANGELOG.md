# Changelog

Each platform has its own version. The first public release is iOS 0.2.0 (Swift Package Manager) and Android 0.1.0
(Maven Central, `ai.pubweb:push`); the earlier entry describes a version that was not published.

## iOS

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

### 0.1.0

- Register and unregister with the app's own Firebase (`firebase-messaging` 25.1.0 or later): `configure`,
  `onNewToken`, `onRegistered`, `PubWebMessagingService`, `requestPushPermission`, `setPushMarketingConsent`,
  `pushOptOut`, `pushOptIn`, `installId`, `status`.
- Sending to Android devices from the PubWeb panel, drawing notifications and counting opens come in a later release.
- Published on Maven Central as `ai.pubweb:push`, depending on `ai.pubweb:analytics`.

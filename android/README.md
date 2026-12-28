# PubWeb Push for Android

Version 0.1.0, package `ai.pubweb.push`. The rules for both platforms are in [`../CONTRACT.md`](../CONTRACT.md); this
file covers what is Android's own.

**What this version does, and what it does not do yet.** It is the register side: it gives PubWeb the device's FCM
address, its notification permission and its marketing consent, takes the address back when the person opts out, and
says what it is doing. Sending pushes to Android devices from the PubWeb panel comes in a later release, and so do
drawing PubWeb notifications (`handle()`), telling a PubWeb push from another one (`isPubWebNotification`) and counting
opens (`notificationOpened`). Until then a message reaches your app's own `onMessageReceived` like any other.

## Install

minSdk 24. From Maven Central, next to PubWeb Analytics, with your app's own Firebase project (`google-services.json`):

```kotlin
dependencies {
    implementation("ai.pubweb:analytics:0.2.0")
    implementation("ai.pubweb:push:0.1.0")
    implementation("com.google.firebase:firebase-messaging:25.1.2")   // your own, 25.1.0 or later
}
```

- PubWeb Analytics 0.2.0 or later (it has the push bridge), configured and started. `ai.pubweb:push` depends on it.
- `firebase-messaging` 25.1.0 or later, declared by your app. The library only compiles against it, so it is not in the
  library's POM and your app's version is the one used. Without it, or with an older one, the library reports
  `provider_missing` and sends nothing; it never crashes.
- The library ships its own R8 rules: they keep the two Firebase members its check looks for, and let an app without
  Firebase build. Your app adds nothing.

## Calls

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        PubWeb.configure("YOUR_APP_KEY")                                     // the key in Apps › Keys
        PubWebPush.configure(this, PubWebPush.Options(channelId = "news"))  // at every launch
        // PubWeb.start(this) only after your app's own consent, as PubWeb Analytics asks
    }
}

// In context, after your app's own explanation (Android 13 and later show the system question):
PubWebPush.requestPushPermission(activity) { allowed -> /* on the main thread */ }

PubWebPush.setPushMarketingConsent(context, true)   // the person agreed to promotions in your app's own screen
PubWebPush.pushOptOut(context)                     // the in-app switch: no PubWeb push to this device
PubWebPush.pushOptIn(context)
PubWebPush.installId                               // this install's id, for "Send test" in the PubWeb panel
PubWebPush.status                                  // Status.REGISTERED, Status.NO_ADDRESS, … (`id` = the contract's text)
```

- Every call returns at once, can come from any thread and never throws; a `null` from Java is ignored. Disk, JSON and
  network run on the library's two threads, never on the app's main thread.
- `configure` belongs in `Application.onCreate`, also when the person turned the statistics off: it is the call that
  sends an unregister still owed. A second call does nothing. `pushOptOut`, `pushOptIn` and
  `setPushMarketingConsent` work before it too and reach the disk at once.
- `setPushMarketingConsent`: `true` only after the person agreed to promotional pushes in your app's own screen,
  `false` for no, `null` for not asked. Only `true` lets promotions through. `PubWeb.reset()` deletes it.
- `Options` (`smallIcon`, `color`, `channelId`, `openActivity`) is kept for the notifications a later version draws.
  `channelId` already counts for the permission: when that channel exists, its state (and its group's) is read.

### The address

Declare the library's service in your app's manifest:

```xml
<service android:name="ai.pubweb.push.PubWebMessagingService" android:exported="false">
    <intent-filter>
        <action android:name="com.google.firebase.MESSAGING_EVENT" />
    </intent-filter>
</service>
```

`PubWebMessagingService` is open: your app can extend it, or keep its own `FirebaseMessagingService` and forward
`onNewToken(token)` to `PubWebPush.onNewToken(context, token)` and `onRegistered(installationId)` to
`PubWebPush.onRegistered(context, installationId)`.

At every launch the library asks Firebase for the address, once analytics has started and the app is on the screen:
`FirebaseMessaging.register()` when your app turned FIDs on (`firebase_messaging_installation_id_enabled` in its
manifest; the FID then arrives through `onRegistered`), `getToken()` otherwise. Once a process has seen an FID, a later
registration token is ignored. The address is never written to disk.

## Permission

`POST_NOTIFICATIONS` is in the library's manifest. The library never asks by itself: `requestPushPermission` is the only
call that shows the question, through a transparent Activity of its own (`ai.pubweb.push.PermissionActivity`, not
exported). When the permission is already granted, or the phone is older than Android 13, `onResult` gets the current
state at once.

The value sent with each register, read at `configure`, at every foreground and after `requestPushPermission`:

- `authorized`: notifications are enabled for the app, and neither the channel the library draws on
  (`Options.channelId` when it exists, else its own `pubweb_push`) nor that channel's group is blocked;
- `not_determined`: Android 13 and later, the permission is not granted, and the app has not asked through
  `requestPushPermission`;
- `denied`: otherwise.

## Status

`PubWebPush.status` follows the contract's table. Android adds `provider_missing`: `firebase-messaging` is not in the
app, or is older than 25.1.0 (found at run time, never by a version text). Below PubWeb Analytics 0.2.0 the status is
`incompatible`, nothing is sent, and one line goes to the log.

## Processes and files

Only the app's main process registers and sends. In another process `pushOptOut`, `pushOptIn` and
`setPushMarketingConsent` still write their file, and the main process sends what they owe at its next `configure`.

The files are in `noBackupFilesDir/pubweb-push/`, next to analytics' `pubweb/`, and are not in backups: `push_opted_out`,
`consent`, `outbox` (the unregisters waiting for an answer), `registered`, `previous_install` and `permission_asked`.
While the phone is locked after a reboot nothing is read or sent, and the next foreground tries again.

## Google Play Data safety

Google counts data that SDKs in your app send off the device. In Play Console › **Data safety**, add these on top of
what PubWeb Analytics declares ([its README](https://github.com/PubWeb-ai/pubweb-analytics/blob/main/android/README.md)):

| Data safety data type | What the library sends | Purposes |
|---|---|---|
| Device or other IDs | the FCM registration token or Firebase installation id, and the install id (`push/register`) | App functionality (the address is collected now; PubWeb sends to Android in a later release). Once you send pushes: Developer communications, and Advertising or marketing for promotional ones |
| Location › Approximate location | PubWeb reads the country from the IP address of the register | Analytics |

- **Encrypted in transit:** yes, with the default endpoint (`https://collect.pubweb.app`).
- **Sharing:** Google does not count as sharing a transfer to a service provider that processes data on your behalf.
  Answer according to your own agreements.
- **Deletion:** `pushOptOut` and `PubWeb.optOut()` send an unregister; answer the deletion question from your own
  process.
- Firebase itself is part of your app: declare what your Firebase setup collects as well.

## Tests

```bash
cd android
./gradlew test
```

JVM unit tests, no emulator, no network: the analytics bridge, Firebase, Android and the clock are replaced by fakes.
When a checkout of `pubweb-analytics` sits beside this repository, the build uses its Android sources for
`ai.pubweb:analytics` (another folder: `-Ppubweb.analyticsAndroidDir=<path>`); without one it takes the published
artifact from Maven Central.

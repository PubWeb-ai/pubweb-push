# PubWeb Push for Android

Version 0.2.1, package `ai.pubweb.push`. The rules for both platforms are in [`../CONTRACT.md`](../CONTRACT.md); this
file covers what is Android's own.

**What this version does.** It gives PubWeb the device's FCM address, its notification permission and its marketing
consent, takes the address back when the person opts out, draws every PubWeb notification itself (`handle()`), tells a
PubWeb push from another one (`isPubWebNotification`) and counts the tap on one (`notificationOpened`). Sending to
Android devices needs your app's Firebase service account uploaded in the PubWeb panel (Apps › Push).

## Install

minSdk 24. From Maven Central, next to PubWeb Analytics, with your app's own Firebase project (`google-services.json`):

```kotlin
dependencies {
    implementation("ai.pubweb:analytics:0.3.0")
    implementation("ai.pubweb:push:0.2.1")
    implementation("com.google.firebase:firebase-messaging:25.1.2")   // your own, 25.1.0 or later
}
```

- PubWeb Analytics 0.3.0 or later (its push bridge records the open), configured and started. `ai.pubweb:push` depends
  on it.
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
  network run on the library's two threads, never on the app's main thread. Two exceptions: `handle` draws on
  Firebase's thread before it returns, and `notificationOpened` reads the library's 32-byte tap key on the caller's
  thread when this process has not read it yet (it reads it at `configure`), inside `StrictMode.allowThreadDiskReads()`.
- `configure` belongs in `Application.onCreate`, also when the person turned the statistics off: it is the call that
  sends an unregister still owed, and its `Options` are the ones the notifications use, also in a process Android starts
  only to deliver a push. A second call does nothing. `pushOptOut`, `pushOptIn` and `setPushMarketingConsent` work
  before it too and reach the disk at once.
- `setPushMarketingConsent`: `true` only after the person agreed to promotional pushes in your app's own screen,
  `false` for no, `null` for not asked. Only `true` lets promotions through. `PubWeb.reset()` deletes it.

### The messaging service

PubWeb sends data-only messages with priority high: they reach `onMessageReceived` in the foreground and in the
background, and the library draws them. Declare the library's service in your app's manifest:

```xml
<service android:name="ai.pubweb.push.PubWebMessagingService" android:exported="false">
    <intent-filter>
        <action android:name="com.google.firebase.MESSAGING_EVENT" />
    </intent-filter>
</service>
```

Or keep your own `FirebaseMessagingService` (an app has only one) and forward the three calls:

```kotlin
class MyMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        if (PubWebPush.handle(this, message)) return    // PubWeb's: drawn, or left out on purpose
        // your app's own messages, or another SDK
    }

    override fun onNewToken(token: String) = PubWebPush.onNewToken(this, token)
    override fun onRegistered(installationId: String) = PubWebPush.onRegistered(this, installationId)
}
```

`PubWebMessagingService` is open: an app that extends it and has messages of its own overrides `onMessageReceived` the
same way (`if (PubWebPush.handle(this, message)) return`, then its own).

### What the library draws

- `title` and `body` of the message, on `Options.channelId` when your app made that channel, otherwise on the library's
  own channel `pubweb_push`. That channel is made at the first PubWeb push the library draws, never before, with
  importance default and the name of the string resource `pubweb_push_channel_name` ("Notifications", with Portuguese
  and Spanish texts). To name it yourself, add a string with that name to your app's `res/values*/strings.xml`.
- `Options.smallIcon` (a monochrome drawable of your app, for the status bar; the app's icon when unset) and
  `Options.color`. One notification per push, gone once tapped.
- Nothing, while `PubWeb.optOut()` or `pushOptOut()` is in force, while notifications are not allowed for the app or
  the channel is blocked, or when the title or the body is missing. `handle` still returns true: the message was
  PubWeb's.
- The library reads `pw`, `title` and `body` and nothing else of the message, and never writes the title or the body.

### A tap on a push

The tap opens `Options.openActivity`, or your app's launch Activity when unset, with the push's values as extras and
the library's proof of them. In that Activity, forward the Intent from `onCreate` and `onNewIntent`:

```kotlin
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // Only on a new start: a restored Activity gets its first Intent again.
    if (savedInstanceState == null) {
        PubWebPush.notificationOpened(this, intent)?.let { link -> openCampaignLink(link) }
    }
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    PubWebPush.notificationOpened(this, intent)?.let { link -> openCampaignLink(link) }
}

// The link is the campaign's: only your own hosts go to your WebView or navigation.
private fun openCampaignLink(link: String) {
    val uri = Uri.parse(link)
    if (uri.host in setOf("example.com", "www.example.com")) open(uri)              // your app's own navigation
    else startActivity(Intent(Intent.ACTION_VIEW, uri))                             // or ignore it
}
```

- Only a tap on a notification the library drew counts. The Activity a tap opens is usually exported, so another app on
  the phone can start it with the same extras; without the library's proof (an HMAC-SHA256 with a key the library made
  on this device, `tap_key`) `notificationOpened` counts nothing and returns null, and `isPubWebNotification(intent)` is
  false. The proof keeps nothing per notification: a tap verifies after the process that drew it ended, and on a
  restored Activity.
- The link is the campaign's, as PubWeb sent it. Check its host against your app's own list before you open it in a
  WebView or in your own navigation, and open any other in the browser or not at all.

- `notificationOpened` returns at once with the push's link, or null, and counts the open in the background. The link
  comes back when its scheme is `http`, `https` or one an Activity of your app views; your app opens it. A test push
  from the panel counts nothing (its link still comes back).
- A tap is read once: the library marks the Intent, so a recreated Activity (a rotation) gets null and counts nothing,
  and so does an Activity opened again from the recent apps. A push counts once per process. After Android ended the
  process, a restored Activity gets its first Intent again, without the mark: hence `savedInstanceState == null` above.
- When your launch Activity is a splash screen that starts another one and finishes, set `Options.openActivity` to the
  Activity that handles the tap, or forward the splash's Intent extras to it.
- A counted open is posted to PubWeb once analytics has started in this launch. Measurement follows analytics' consent:
  with analytics not started in the launch, or opted out, the open is dropped. An open PubWeb has not answered is
  retried, also in a later launch, for up to 7 days.
- A counted open is also recorded as analytics' `notification_open`, with the push's campaign and delivery (`c`, `d`),
  through PubWeb Analytics 0.3.0's bridge. With an older analytics, which your app would have to force, only PubWeb's
  own count of the open remains.
- `isPubWebNotification(intent)` is true for the Intent of such a tap (with its proof), `isPubWebNotification(message)`
  for a PubWeb message. For a notification PubWeb did not send, keep calling analytics' own
  `PubWeb.notificationOpened()`; never call it for a PubWeb push too.

### The address

At every launch the library asks Firebase for the address, once analytics has started and the app is on the screen:
`FirebaseMessaging.register()` when your app turned FIDs on (`firebase_messaging_installation_id_enabled` in its
manifest; the FID then arrives through `onRegistered`), `getToken()` otherwise. Once a process has seen an FID, a later
registration token is ignored. The address is never written to disk.

## Permission

`POST_NOTIFICATIONS` is in the library's manifest. The library never asks by itself: `requestPushPermission` is the only
call that shows the question, through a transparent Activity of its own (`ai.pubweb.push.PermissionActivity`, not
exported). When the permission is already granted, or the phone is older than Android 13, `onResult` gets the current
state at once. It makes its own channel only when notifications are already allowed, so that on Android 13 an app that
targets 12L or lower never gets the system question from it.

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

Only the app's main process registers and sends, and counts a tap. In another process `pushOptOut`, `pushOptIn` and
`setPushMarketingConsent` still write their file, and the main process sends what they owe at its next `configure`.
`handle` draws in any process, from what the main process wrote: no notification while the unregister of the install
it last registered waits in `outbox`, or while no register has left the device since the last unregister.

The files are in `noBackupFilesDir/pubweb-push/`, next to analytics' `pubweb/`, and are not in backups:
`push_opted_out`, `consent`, `outbox` (the unregisters and the opens waiting for an answer), `registered`,
`previous_install`, `permission_asked` and `tap_key` (made at the first notification drawn; it never leaves the device).
While the phone is locked after a reboot nothing is read, sent or drawn, and the next foreground tries again.

## Google Play Data safety

Google counts data that SDKs in your app send off the device. In Play Console › **Data safety**, add these on top of
what PubWeb Analytics declares ([its README](https://github.com/PubWeb-ai/pubweb-analytics/blob/main/android/README.md)):

| Data safety data type | What the library sends | Purposes |
|---|---|---|
| Device or other IDs | the FCM registration token or Firebase installation id, and the install id (`push/register`) | App functionality; Developer communications; Advertising or marketing when you send promotional pushes |
| App activity › App interactions | a tap on a PubWeb notification: the install id and the push's campaign and delivery (`push/interaction`) | Analytics |
| Location › Approximate location | PubWeb reads the country from the IP address of the register | Analytics |

- **Encrypted in transit:** yes, with the default endpoint (`https://collect.pubweb.app`).
- **Sharing:** Google does not count as sharing a transfer to a service provider that processes data on your behalf.
  Answer according to your own agreements.
- **Deletion:** `pushOptOut` and `PubWeb.optOut()` send an unregister; answer the deletion question from your own
  process.
- The library draws the title and the body PubWeb sends, and never sends or keeps them. Firebase itself is part of your
  app: declare what your Firebase setup collects as well.

## Tests

```bash
cd android
./gradlew test
```

JVM unit tests, no emulator, no network: the analytics bridge, Firebase, Android and the clock are replaced by fakes.
When a checkout of `pubweb-analytics` sits beside this repository, the build uses its Android sources for
`ai.pubweb:analytics` (another folder: `-Ppubweb.analyticsAndroidDir=<path>`); without one it takes the published
artifact from Maven Central. With `PUBWEB_PUSH_WIRE_OUT=<file>` the recording test writes the requests of its story
(a register, one tap, the opt-out's unregister, and the analytics batch with the tap's `notification_open`) to that
file, for PubWeb's server contract tests.

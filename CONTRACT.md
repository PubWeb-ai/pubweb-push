# PubWeb Push SDK — contract v1

> **v1, 2026-12-24; Android's drawing and tap 2026-12-28.** Register and unregister: iOS and Android from PubWebPush
> 0.1.0. The tap on a PubWeb push (`isPubWebNotification`, `notificationOpened`, the interaction call, the opens in
> `outbox`): iOS and Android from PubWebPush 0.2.0, Android with `handle`, which draws the notification. The wire and
> the libraries only: this contract never says how PubWeb decides.

One contract for the two libraries of this repository, `ios/` (Swift: `PubWebPush`, Swift Package Manager) and
`android/` (Kotlin: `ai.pubweb:push`, Maven Central), and the three calls they post. Both follow register and
unregister from PubWebPush 0.1.0, and `isPubWebNotification`, `notificationOpened` and the interaction from 0.2.0. The
Android library also draws every PubWeb notification itself (`handle`) from 0.2.0.

Push is a library of its own. It needs PubWeb Analytics (`pubweb-analytics`, with its own `CONTRACT.md`) in the same
app, configured and started: every push call names the install that analytics created, and the push endpoints come
from the analytics endpoint.

## What this library is

A customer puts it in their own app, next to PubWeb Analytics. It gives PubWeb the device's push address, takes it back
when the person opts out, draws a PubWeb push (Android), and reports a tap on one.

- It never shows the system's notification question by itself. `requestPushPermission` is the only call that can show
  it, and the app makes that call in context, after its own explanation.
- It reads the permission without asking: at `configure`, at every foreground and after `requestPushPermission`.
- A promotional push reaches a device only with `marketing_consent` true, which the app sets after the person agreed in
  the app's own screen (App Review Guideline 4.5.4). The app also offers, inside the app, a switch that stops PubWeb
  pushes (`pushOptOut` / `pushOptIn`). The library asks the person nothing itself.
- It never writes the push address to disk, never replaces a method of the app or of the system for notifications, and
  never sets the app's notification delegate. iOS: it never reads the title or the body of a push. Android: it reads
  them only to draw the notification, and never writes or sends them.
- iOS: no dependency besides PubWeb Analytics. Android: the app's own Firebase project (its `google-services.json`) and
  `firebase-messaging` 25.1.0 or later, which the app declares itself.
- No e-mail, phone, name, IDFA, GAID, IDFV, ANDROID_ID, App Set ID or ad click id, as in analytics.

## Identity

- `install_id`: the analytics install id (analytics `CONTRACT.md`, Identity). This library mints none.
- The address. iOS: the APNs device token as lowercase hex, two characters per byte. Android: the FCM registration
  token or the Firebase installation id (FID), as Firebase gives it. It is opaque: the library never checks its length
  or format. PubWeb takes an APNs token of 16 to 128 bytes (32 to 256 lowercase hex characters) and an FCM address of 1
  to 2,048 printable ASCII characters (`!` to `~`, so no space; Firebase's addresses are), and refuses any other with
  422 `bad_address` (Answers).
  Once a process has seen an FID, a later registration token is ignored.
- The address lives in memory only and is asked for again at every launch. iOS: the app calls
  `registerForRemoteNotifications()` at every launch and passes the token to `setPushToken`. Android: the library asks
  Firebase, `register()` when the app turned FIDs on (`firebase_messaging_installation_id_enabled` in its manifest) and
  `getToken()` otherwise, once analytics has started, the app is on the screen and no opt-out is in force, and again at
  the next foreground while none came.
- A launch, here as in analytics (`app_open`), is a process of the app that came to the screen. A process the system
  starts in the background, such as one woken to show a push, is not a launch.

## API (the same names and meaning on both platforms)

| | iOS: `PubWebPush` | Android: `ai.pubweb.push.PubWebPush` |
|---|---|---|
| set up, at every launch | `configure(options:)` | `configure(context, options)` |
| the address | `setPushToken(_ token: Data)` | `onNewToken(context, token)`, `onRegistered(context, fid)` |
| the system question | `requestPushPermission(provisional: Bool = false) async -> Bool` | `requestPushPermission(activity, onResult)` |
| PubWeb's or not | `isPubWebNotification(_ userInfo:) -> Bool` | `isPubWebNotification(message)`, `isPubWebNotification(intent)` |
| drawing it | — | `handle(context, message): Boolean`, `PubWebMessagingService` |
| a tap | `notificationOpened(_ userInfo:) -> URL?` | `notificationOpened(context, intent): String?` |
| the in-app switch | `pushOptOut()`, `pushOptIn()` | `pushOptOut(context)`, `pushOptIn(context)` |
| promotions | `setPushMarketingConsent(_ granted: Bool?)` | `setPushMarketingConsent(context, granted: Boolean?)` |
| this install | `installId: String?` | `installId: String?` |
| what it is doing | `status: Status` | `status: Status` |
| its version | `version` | `VERSION` |

- `configure` at every launch, in `application(_:didFinishLaunchingWithOptions:)` (iOS) or `Application.onCreate`
  (Android), before or after `PubWeb.configure`, also when the person has turned the statistics off: it is the call
  that sends an unregister still owed. It shows no question. A second call does nothing. `Options`: iOS `environment`
  (`automatic` by default; `sandbox` or `production` for a build whose signing says otherwise); Android `smallIcon`,
  `color`, `channelId`, `openActivity`.
- `setPushToken` from `application(_:didRegisterForRemoteNotificationsWithDeviceToken:)`. Android: `onNewToken` and
  `onRegistered` from the app's own `FirebaseMessagingService`; `PubWebMessagingService` makes both calls itself.
- `requestPushPermission` is the only call that can show the system question. iOS asks for alerts, sounds and badges,
  and for provisional authorization when `provisional` is true (iOS only). The answer is true when notifications are
  allowed after it (iOS: `authorized`, `provisional` or `ephemeral`). Android: `onResult(allowed)` runs on the main
  thread, true = `authorized`; when the permission is already granted, or the system has no question to show, it gets
  the current state at once.
- `isPubWebNotification` is true for a push PubWeb sent (Payload). The app hands every other notification to its own
  code or SDK. Android: for a message, as `handle` decides; for an Intent, the one a tap on a PubWeb notification
  opened.
- `handle` (Android), from `onMessageReceived` of the app's `FirebaseMessagingService`: false = not PubWeb's, the app
  handles it. true = PubWeb's: the library drew it, or chose not to (Opt-out, Payload). It draws on the caller's thread,
  Firebase's own, before it returns, because the system may end the process once `onMessageReceived` has returned;
  called on the main thread, it draws on the library's own thread.
- `notificationOpened`, from the tap. iOS: in `userNotificationCenter(_:didReceive:withCompletionHandler:)`, for the
  default action. Android: in `onCreate` and `onNewIntent` of the Activity the tap opens; a tap is read once: the
  library marks the Intent, so a recreated Activity does not count it again, and an Activity opened again from the
  recent apps (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`) counts nothing and returns null. After its process ended, a
  restored Activity gets its first Intent again, without the mark: the app calls `notificationOpened` from `onCreate`
  only when `savedInstanceState` is null. It counts the open (Payload) and returns the push's link, or nil/null. The app
  opens the link itself, with its own navigation. Analytics' `PubWeb.notificationOpened()` stays for notifications
  PubWeb did not send.
- Where a tap comes from. iOS: from the system's notification response, which another app cannot make. Android: the
  Activity a tap opens is usually exported, so any app on the phone can start it with the extras of a PubWeb tap. The
  library counts an open, returns a link and answers true to `isPubWebNotification(intent)` only for an Intent that
  carries the proof it drew into that notification (Payload); for any other it counts nothing and returns null/false.
- The link is the campaign's, as PubWeb sent it, on both platforms: the app checks its host against its own list before
  it opens it in a WebView or in its own navigation, and opens any other in the browser or not at all.
- `pushOptOut()` stops PubWeb pushes to this device, for this launch and the next ones. `pushOptIn()` allows them again
  and registers at once. Neither changes analytics or the marketing consent.
- `setPushMarketingConsent`: true = the person agreed to promotional pushes in the app's own screen; false = no;
  nil/null = not asked. Only true lets promotions through; the other pushes go either way. It is kept on the device and
  sent with every register; a change is posted at once.
- `installId`: this install's id, for "Send test" in the PubWeb panel. nil/null until analytics has read its files in
  this launch.
- `status`: below. `version` / `VERSION`: this library's version, sent as `sdk_version`.

Every call returns at once, can come from any thread and never throws (Android: a `null` from Java is ignored), except
that Android's `handle` draws before it returns. `pushOptOut`, `pushOptIn` and `setPushMarketingConsent` work before
`configure` too and reach the disk at once. Nothing of this library (disk, JSON, network) runs on the app's main thread;
Android's `handle` and `isPubWebNotification(message)` read `pw` on the caller's thread, Firebase's own for a message,
and `notificationOpened` and `isPubWebNotification(intent)` read `tap_key` (32 bytes) there when the process has not
read it yet, which it does at `configure`.
Android with more than one process: only the main process registers and sends, and counts a tap; `handle` works in any
process. In another process `pushOptOut`, `pushOptIn` and
`setPushMarketingConsent` write their file, and the main process sends what they owe at its next `configure`.
Android: `PubWebMessagingService` is open. The app declares it in its manifest with Firebase's messaging action, or
forwards `handle`, `onNewToken` and `onRegistered` from its own messaging service.
`PubWeb.optOut()` of analytics also stops push (Opt-out).

## Status

| `status` | The first of these that holds |
|---|---|
| `incompatible` | The PubWeb Analytics in the app is older than this library needs (Versions). Nothing is sent. |
| `provider_missing` | Android only: Firebase Messaging is missing or older than 25.1.0. Nothing is sent. |
| `not_configured` | `configure` has not been called in this process. |
| `analytics_opted_out` | `PubWeb.optOut()` is in force. |
| `push_opted_out` | `pushOptOut()` is in force. |
| `waiting_for_analytics` | Analytics is not configured or not started in this process, or has no install id yet; the app has not come to the screen yet; or the library's files cannot be read yet. |
| `no_address` | No address in this process yet. |
| `refused` | The last register posted was refused: 404, 400, 413, 422 or another 4xx (Answers), and no other is due. |
| `registering` | A register is under way, waits for its retry, or is due. |
| `registered` | A register was accepted in this launch. |

iOS: `PubWebPush.Status`, a `String` enum with these raw values. Android: the enum `PubWebPush.Status`, whose `id` is
the same text.

## When the library registers

A register is sent only while all of these hold: `configure` was called in this process; analytics is configured,
started and not opted out, and has an install id; the app has come to the screen in this process; the library has an
address; `pushOptOut()` is not in force; the library's files can be read; no unregister of that install is in `outbox`
(Delivery); no register with that key was answered 404 in this launch; Android: this is the main process.

Then it is sent:
- once per launch, as soon as all of the above hold;
- again in the same launch when the address, the permission or the marketing consent differs from the last register
  posted: the address and the consent are compared when the app sets them, the permission at every foreground and after
  `requestPushPermission`;
- again after `reset()` (for the new install) and after `pushOptIn()`;
- again once an unregister of this install has left `outbox` and nothing stops a register any more, as after
  `PubWeb.optOut()` followed by `PubWeb.optIn()` and `start()` in the same launch.

It is sent whatever the permission: `denied` and `not_determined` are reported too. The body is built when it leaves,
with the values of that moment. At most one register waits: a newer one replaces it.

Permission values:
- iOS: `authorized`, `provisional`, `ephemeral`, `denied`, `not_determined`. A value a later iOS adds is sent as
  `not_determined`.
- Android: `authorized` when notifications are enabled for the app and neither the channel the library draws on nor its
  group is blocked; `not_determined` on Android 13 and later while the permission is not granted and the app has not
  asked through `requestPushPermission`; `denied` otherwise.

## Opt-out

- `PubWeb.optOut()` and `pushOptOut()` each send an unregister. After `PubWeb.optOut()` returns, no register and no open
  starts; after `pushOptOut()` returns, no register starts. The last check and the start of a request are one step, and
  a request under way is cut. What was already given to the network cannot be called back; the unregister that follows
  it undoes it, and goes a second time when that register's outcome is unknown (A cut register, below).
- The library keeps no count of its own of `PubWeb.optOut()` calls. It reads analytics' opt-out from analytics, which
  counts a `PubWeb.optOut()` from the moment it is called until analytics has applied it, and tells the library on the
  thread of the call, before the call returns (analytics `CONTRACT.md`, Push support). So the last check before a
  register sees an opt-out that analytics' own queue has not reached yet.
- The unregister is the one request that goes after an opt-out. It is written to `outbox` before it is sent and stays
  there, across kills and launches, until an answer in its table, or one of its bounds, removes it (Answers). It carries
  the key and endpoint of its install, so it leaves even in a launch where analytics is not configured.
- An opt-out sends an unregister for every install a register may have reached: the one in `registered` and those in
  `previous_install` (reset() below), each once, the older installs first. `registered` is written before a register
  leaves, so an install in neither has had no register, and is sent nothing.
- `PubWeb.optOut()` also deletes the opens still waiting: they were measured before the opt-out.
  `pushOptOut()` keeps them.
- **Self-heal.** Before a register leaves, the library writes `registered`: the install id, the key and the endpoint,
  never the address. A register that cannot write it does not leave (backoff). So a register whose answer never came (a
  kill, a cut request, no network) is covered as well as an accepted one. At `configure`, and every time it learns the
  analytics state, while `PubWeb.optOut()` or `pushOptOut()` is in force, a `registered` or `previous_install` with no
  unregister waiting gets one. So an opt-out the library did not see, made before `configure` in a launch or while its
  files were hidden, is still sent. `registered` and `previous_install` are deleted when the unregister of their install
  leaves `outbox`, so a settled opt-out sends nothing more.
- **A cut register.** The bytes of a register under way at an opt-out may already have reached PubWeb, and PubWeb may
  take that request after the unregister that follows it. PubWeb applies the calls of one install in the order it takes
  them, so that register would win: the device would stay active while opted out, and nothing would heal it, since
  `registered` goes with the unregister. So when an opt-out comes while a register of an install is under way (it has
  started), and that register ends with no answer or with an answer other than 2xx or 4xx, the unregister of that
  install goes once more: the 2xx or 409 that would delete its entry keeps it in `outbox` instead, and it is sent again
  60 seconds after that answer, or in the next process if that comes first (a kill or a relaunch). Then the last call
  PubWeb takes for that install is an unregister. Any other answer to the first send does what its table says; the
  second then follows the next 2xx or 409 of that process, or is the first send of the next process (after a 404, which
  waits for the next process anyway). At most one more send per cut; none when no register was under way or it had not
  started, and none when its answer came (a 2xx: PubWeb took it before the unregister left; a 4xx: PubWeb took
  nothing). The second send is one of the entry's own: it counts toward its bounds (Answers), its answer does what its
  table says, and `registered` and `previous_install` stay until it leaves `outbox`. `pushOptIn()` drops it as it drops
  the first. A register that ended with no answer before the opt-out came is not a cut register.
- A waiting unregister is dropped only by `pushOptIn()`, and only the one for the current install that is not under way;
  `pushOptIn()` then registers. `PubWeb.optIn()` drops nothing: the unregister goes first, and the register follows once
  analytics has started again.
- `pushOptOut()` is a file of its own (`push_opted_out`: it exists = opted out). While the write fails it is tried again
  every second. Only `pushOptIn()` removes it.
- What the person sees. iOS: this library has no part in showing a push, so pushes stop once the unregister has been
  accepted, and one sent before that can still appear. Android: the library draws every PubWeb notification itself and
  draws none while `PubWeb.optOut()` or `pushOptOut()` is in force, also before the unregister is accepted. It reads
  that in any process, also one woken only for the push: `pushOptOut()` or `pushOptIn()` of the process, else
  `push_opted_out`; analytics' opt-out, once analytics knows it in the process; and its own files, which hold what the
  main process heard: it draws nothing while the unregister of the install in `registered` waits in `outbox` (an opt-out
  always owes that one), nor while `registered` names no install (no register has left this device since its last
  unregister left `outbox`). An older install's unregister still waiting says nothing about the register after it. So a
  push that arrives late, after its unregister was accepted, is not drawn either.

## reset()

- `PubWeb.reset()` gives the device a new install id (analytics `CONTRACT.md`). The library registers the same address
  under the new install at once, with no new permission question. Once that register is accepted, the address belongs
  to the new install.
- Until then the library keeps the old install: in `registered` until the new install's first register leaves, then in
  `previous_install` (install id, key, endpoint; at most 10 installs, the oldest dropped first). The new install is
  answered 409 until PubWeb knows it; the first 409 calls `PubWeb.flush()`.
- If `PubWeb.optOut()` or `pushOptOut()` comes while `previous_install` is there, the unregister goes for both installs.
  Otherwise the library never sends an unregister for the old install.
- When analytics could not write the new id (a full disk), the old install stays where it is and nothing is registered
  until analytics has an install again.
- A change of install the library was not told about (analytics lost, or could not read, its id file) is found by
  comparing the install with `registered`: the one in `registered` goes to `previous_install`, with the same rules.
- `reset()` deletes the marketing consent (back to not asked): a `reset()` analytics makes while the library is
  configured in the process, which is why `configure` comes first in the launch. A change of install the library was
  not told about keeps it. The push opt-out stays, as analytics' opt-out does.

## Payload the library reads

- iOS: `userInfo["pw"]`, a dictionary of strings. The alert itself (`aps`) is never read.
- Android: a data message, which PubWeb sends with priority high, with `pw` (the same object, as JSON text), `title` and
  `body`. Nothing else is read.

```json
{"aps": {"alert": {"title": "…", "body": "…"}}, "pw": {"d": "uuid", "c": "uuid", "t": "…", "l": "https://…"}}
```

| Key of `pw` | What it is | Present |
|---|---|---|
| `d` | the delivery: this push to this device | always |
| `c` | the campaign | in a push of a send; absent in a test push (Send test in the panel) |
| `t` | the signature of this delivery: opaque, never read, sent back unchanged | with `c` |
| `l` | the link the push opens | when the send has one |

- A push is PubWeb's when `pw` has a string `d`. Android: when `pw` is one JSON object with a string `d`; anything else,
  broken JSON included, is not PubWeb's, and `handle` returns false.
- `c` and `d` are lowercase UUIDs. `t` is a non-empty string. Keys the library does not know are ignored.
- An open counts when `pw` has `c`, `d` and `t` in those forms: the library posts the interaction (Wire) and records
  analytics' `notification_open` with props `c` and `d`. Otherwise, as for a test push, which carries `d` only, it posts
  and records nothing. A push counts once per process; a second tap on it counts nothing more. Android records
  `notification_open` through the bridge call of PubWeb Analytics 0.3.0 (level 2, Versions); with an older analytics
  the open is counted through the interaction only, never through the app's `PubWeb.notificationOpened()`.
- An open waits, in memory, for analytics to start in this launch. With analytics not started in the launch, or opted
  out, it is dropped. Opens count whether or not `pushOptOut()` is in force: measurement follows analytics' consent.
- The link is returned, counted or not, when its scheme is `http` or `https`, or a scheme the app itself declares (iOS:
  its `CFBundleURLTypes`; Android: an Activity of the app's own package views it), and, on Android, only for a tap
  whose proof matches. Anything else, a relative link, or none: nil/null. The app still checks the link's host (API).
- Android, `handle`: the library draws `title` and `body` on `Options.channelId` when that channel exists, otherwise on
  its own channel, `pubweb_push` (made at the first PubWeb push it draws and never before, importance default, named by
  the string resource `pubweb_push_channel_name`, which the app can replace), with `Options.smallIcon` (the app's icon
  when unset or not drawable) and `Options.color`; one notification per delivery, gone once tapped. A tap opens
  `Options.openActivity` (the app's launch Activity when unset; with neither, the notification has no tap) with the
  push's `pw` as string extras and their proof: HMAC-SHA256 over `d`, `c`, `t` and `l`, each marked present or absent
  and written with its length, keyed with `tap_key` (Files). The proof needs no state per notification, so a tap
  verifies in any process, after the process that drew it ended, and on a restored Activity. When no key can be kept
  (the folder cannot be written) the notification still shows, and its tap opens the app and counts nothing. A
  notification an older library drew has no proof: its tap counts nothing. It draws nothing, and still returns true,
  while `PubWeb.optOut()` or `pushOptOut()` is in force (Opt-out, What the person sees), while the permission is not
  `authorized`, while its folder cannot be read, or when `title` or `body` is missing or blank.

## Wire

`POST` JSON, UTF-8, `Content-Type: application/json`, with analytics' user agent (`PubWebSDK/<analytics version> …`,
analytics `CONTRACT.md`, Wire). The library takes no endpoint of its own: it replaces the last path segment of the
analytics endpoint with `push/register`, `push/unregister` or `push/interaction`, keeping the scheme,
host, port and the rest of the path, without query or fragment. `…/api/sdk/batch` gives `…/api/sdk/push/register`.

Register:

```json
{
  "k": "key",
  "v": 1,
  "install_id": "8f0c...",
  "platform": "ios",
  "provider": "apns",
  "address_type": "apns",
  "address": "4a7f...e1",
  "env": "production",
  "permission": "authorized",
  "marketing_consent": true,
  "app_version": "3.4.1",
  "sdk_version": "0.1.0",
  "os_version": "18.2",
  "locale": "pt-BR",
  "timezone": "America/Sao_Paulo",
  "device_type": "phone"
}
```

Android sends the same keys with `"platform": "android"`, `"provider": "fcm"`, `"address_type": "fcm_fid"` or
`"fcm_token"`, and no `env`.

- `k`: the analytics key. `v`: 1.
- `platform`: `ios` | `android`. `provider`: `apns` | `fcm`. `address_type`: `apns` | `fcm_token` | `fcm_fid`.
- `address`: see Identity.
- `env`: only with `apns`. `sandbox` or `production`, read from the build's provisioning profile (`aps-environment`; a
  build with none = `production`), or `Options.environment` when the app sets it.
- `permission`: see When the library registers.
- `marketing_consent`: `true` | `false` | `null`, always present.
- `app_version`, `os_version`, `locale`, `timezone`, `device_type`: the values of analytics' envelope (`app.version`,
  `device.os_version`, `device.lang`, `device.tz`, `device.type`), read when the body is built.
- `sdk_version`: this library's version.

Unregister:

```json
{"k": "key", "v": 1, "install_id": "8f0c..."}
```

Interaction, one per counted tap (`install_id` = the install when the person tapped):

```json
{"k": "key", "v": 1, "install_id": "8f0c...", "c": "uuid", "d": "uuid", "t": "...", "type": "open"}
```

- `k`: the analytics key of that install, kept with the open in `outbox`. `v`: 1.
- `install_id`: that install's id, lowercase, as analytics gave it.
- `c`, `d`, `t`: the push's `pw.c`, `pw.d` and `pw.t`, unchanged.
- `type`: `open`, a tap on the notification itself (the default action). It is the only value of v1.
- Only a push whose `pw` has `c`, `d` and `t` is posted (Payload): a test push posts nothing.

No other field is sent, and no field above is left out, except `env` with `fcm`. The libraries write the keys in the
order shown.
Tests record the bodies they send to the file named by `PUBWEB_PUSH_WIRE_OUT`, a variable of their own, so a push
recording never mixes with an analytics one: a JSON array of
`{"path": "push/register" | "push/unregister" | "push/interaction", "body": …}`,
each body as it was sent. The story, on both platforms: a register, one tap on a PubWeb push (the interaction),
`pushOptOut()`'s unregister, and last the analytics batch that carries the tap's `notification_open` with `c` and `d`
(`"path": "sdk/batch"`), sent by PubWeb Analytics' own engine through the call the bridge makes.

## Answers

Every 4xx ends a stored entry; only an unregister answered 404 waits, and for at most `N` = 30 processes answered 404.
The one exception is the unregister a cut register owes once more (Opt-out): its first 2xx or 409 keeps it for that
second send. No stored unregister is sent in more than 100 processes, whatever the answers (the second send after a
cut register counts as one more): in the next one it is deleted unsent, as an answer in its table would. A register is
never stored: it is built again at every launch.

Register:

| Answer | What the library does |
|---|---|
| 2xx (PubWeb answers 202) | done for this launch (`registered` was written before it left): deletes `previous_install` when it names another install, backoff back to the start |
| 409 `install_unknown`: PubWeb does not know this install yet | keeps the register waiting, backoff. The first 409 after each launch and each change of install also calls `PubWeb.flush()`, so the install's first analytics batch leaves at once |
| 404 `key_unknown`: the key is unknown, the app's statistics are off in PubWeb, or the account is paused | no register with that key until the next launch; `status` is `refused` |
| 429, 503 | keeps it, waits `Retry-After` (whole seconds), or the backoff when it is missing |
| 400, 413, 422, any other 4xx | this body is not sent again; the next register goes when a trigger above changes it, or at the next launch; `status` is `refused` |
| anything else, or no network | keeps it, backoff |

Unregister:

| Answer | What the library does |
|---|---|
| 2xx (PubWeb answers 202) | deletes the entry, and `registered` and `previous_install` when they name its install. Final: PubWeb applies an unregister it answered 2xx also when the account is paused or the app's statistics are turned off afterwards. An entry a cut register owes once more is kept for its second send instead (Opt-out) |
| 409 `install_unknown` | the same: PubWeb holds nothing for that install |
| 404 `key_unknown`: the key is unknown, the app's statistics are off in PubWeb, or the account is paused | keeps the entry and sends it again only in the next process; after `N` = 30 processes answered 404, deletes it as above. A pause or statistics turned off never deletes it otherwise: it goes once the key is known again |
| 429, 503 | keeps it, waits `Retry-After` (whole seconds), or the backoff |
| 400, 413, 422, any other 4xx | deletes it as above: the same body would be refused again |
| anything else, or no network | keeps it, backoff, and again in the next process (at most 100 processes in all) |

Interaction: PubWeb answers 204 to every interaction it reads, counted or not, and the answer never says which. A
repeat of one delivery, a body it cannot match to a push, an unknown key or install: 204, and the library deletes the
entry. Only a rate limit answers otherwise (429), and 503 when PubWeb cannot store the open at that moment (the
library keeps the entry and sends it again).

| Answer | What the library does |
|---|---|
| 2xx (PubWeb answers 204) | deletes the entry |
| 429, 503 | keeps it, waits `Retry-After` (whole seconds), or the backoff |
| 400, 404, 409, 413, 422, any other 4xx | deletes the entry |
| anything else, or no network | keeps it, backoff, and again in the next process; an open older than 7 days by the phone's clock is deleted unsent |

## Delivery

- One request at a time, in this order: unregisters (oldest first), opens (oldest first), the
  register. A register waits while an unregister of the same install is in `outbox`, also one answered 404 in this
  launch, which goes again only in the next process: so a register never overtakes an unregister of its install. PubWeb
  applies the calls it takes for one install in the order they arrive.
- A register that an opt-out cut may still arrive after the unregister that follows it. Its install's unregister then
  goes a second time, 60 seconds after the answer to the first or in the next process, whichever comes first; the
  unregisters of other installs go meanwhile (Opt-out, A cut register).
- Backoff: 1 s, doubling, at most 5 minutes; back to the start after any 2xx; every process starts again at 1 s.
  `Retry-After` counts only as whole seconds above 0; anything else in it means the backoff.
- A redirect is never followed: it is "anything else". The requests go through analytics' own connection, which sends no
  cookie, keeps none and caches nothing.
- `outbox` is sent whenever the library runs in the app's main process with `configure` called, also in a process the
  system started in the background. An unregister needs only what it stores; an open also needs analytics not opted out.
  The register waits for a launch (above).
- iOS: a request under way when the app leaves the screen asks the system for the time to finish (a background task).

## Files

iOS: `Library/Application Support/<bundle>.pubweb-push/`. Android: `context.noBackupFilesDir/pubweb-push/`. Next to
analytics' own folder, which this library never touches. Not in backups.

- `push_opted_out`: exists = `pushOptOut()` is in force.
- `consent`: `true` or `false`; absent = not asked. A value that cannot be written is tried again every second until
  the latest one is stored; a withdrawal (`false`, or not asked) that cannot be written deletes the file first, so a
  later launch reads not asked, never an earlier `true`.
- `outbox`: the unregisters and opens waiting for an answer, each with its install id, key and
  endpoint; an unregister also with the number of processes it was sent in (the second send after a cut register counts
  as one more) and of those answered 404 (Answers); an open also with `c`, `d`, `t` and the time of the tap. Whether a
  cut register owes a second send is not written: an entry kept for it is still in `outbox`, so a kill leaves it to the
  next process.
- `registered`: the install id, key and endpoint of the last register that left, written before it left.
- `previous_install`: the install id, key and endpoint of each install that `reset()` replaced (at most 10, the oldest
  dropped first), until the new install's register is accepted or its own unregister leaves `outbox`.
- Android only, `permission_asked`: exists = the app asked through `requestPushPermission`.
- Android only, `tap_key`: 32 random bytes (`SecureRandom`) that sign the taps of the notifications the library draws
  (Payload). Made once, at the first notification drawn (never at `configure`), under a lock of the file itself, so that
  two processes drawing at once make one key; the same ever after. One a kill left short is made again. It never leaves
  the device.

Each write replaces its file whole, except `tap_key`, written in place under its lock. iOS: the files are readable from
the first unlock on; `push_opted_out` has no file protection, so it can be written before. Any other file in the folder
(one a kill left in the middle of a write) is deleted when the folder opens (Android: by the main process; drawing a
push in any process reads, and writes only `tap_key`). The folder is made at the first write: a launch with nothing to
keep writes nothing.
While the folder cannot be read (the phone is still locked after a reboot), the library sends nothing and tries again
at the next foreground. The address, the title and the body are never written.

## Versions

- Each library has its own version. This contract is v1: `"v": 1` in every body.
- PubWebPush needs PubWeb Analytics with push support at level 1 or above. PubWeb Analytics 0.2.0 is level 1; 0.1.x has
  none. Android: analytics 0.3.0 is level 2, whose `notificationOpened(campaign, delivery)` records the open's
  `notification_open`; Android PubWebPush 0.2.0 depends on analytics 0.3.0, and with level 1 it does everything else.
- The library reads the level from the analytics library while the app runs, never from a number copied when it was
  built.
- Below the level it needs, the library sends nothing, writes one line to the system log
  (`PubWebPush <version> needs PubWeb Analytics 0.2.0 or later`), and `status` is `incompatible`.
- A later PubWeb Analytics keeps every earlier level working. A change that cannot keep one makes an older PubWebPush
  stop building against it, never run with another meaning.

## iOS: push types and interruption levels

Each row says what PubWeb sends in this version and what the app does for it. Apple describes each type and level in
its own documentation; the README quotes it.

| Push type | What PubWeb sends | What the app does |
|---|---|---|
| alert, a visible notification | every PubWeb push of this version; the library reads only `pw` | turns on Push Notifications for the app, calls `registerForRemoteNotifications()` at every launch, passes the token to `setPushToken`, asks for permission in context, forwards taps to `notificationOpened` |
| background (`content-available`, no alert) | none in this version; a later one follows Apple's line "don't try to send more than two or three per hour" | nothing for PubWeb |
| any other type Apple offers | never | handles it with its own sender; `isPubWebNotification` is false for it |

| Interruption level | What PubWeb sends | What the app does |
|---|---|---|
| passive | not offered in this version | nothing |
| active | PubWeb's payload names no level in this version; iOS gives the push the level it gives a push that names none (Apple's text in the README) | nothing |
| time-sensitive | never offered | nothing: PubWeb never asks the app for it |
| critical | never offered | nothing: PubWeb never asks the app for it |

Provisional authorization (iOS only) is a permission, not a level: `requestPushPermission(provisional: true)` asks for
it, the register then sends `provisional`, and a PubWeb send includes those devices unless the send is set to leave them
out. No Notification Service Extension is needed in this version.
Android has none of these choices for PubWeb: every PubWeb push is a data message with priority high, which the library
draws (`handle`).

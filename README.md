# PubWeb Push

The push library of [PubWeb](https://pubweb.ai) for your own mobile app. It gives PubWeb this device's push address,
takes it back when the person opts out, and reports a tap on a PubWeb push, so that you can send the app's push
notifications from the PubWeb panel. It never shows the system's notification question by itself, never keeps or sends
the title or the body of a push (on Android it reads them only to draw the notification; on iOS, never), and never sets
your app's notification delegate.

| Platform | Install | Version | Guide |
|---|---|---|---|
| iOS | Swift Package Manager, product `PubWebPush` | 0.2.1 | below |
| Android | Maven Central, `ai.pubweb:push` | 0.2.1 | [`android/README.md`](android/README.md) |

It needs [PubWeb Analytics](https://github.com/PubWeb-ai/pubweb-analytics) in the same app, configured and started:
every push call names the install that analytics created. Every call, field and answer is in
[`CONTRACT.md`](CONTRACT.md).

**Android:** the Android library registers the device, its permission and its marketing consent, draws every PubWeb
notification itself and counts the tap on one. Sending to Android devices needs the app's Firebase service account
uploaded in the PubWeb panel (Apps › Push).

## iOS

### Requirements

- iOS 15 or later. (`Package.swift` also declares macOS 13, so that the package's own tests run on a Mac.)
- Swift tools 5.9: Xcode 15 or later.
- PubWeb Analytics 0.4.0 or later (Swift Package Manager resolves it with this package).

### Install

In Xcode: **File › Add Package Dependencies…**, enter `https://github.com/PubWeb-ai/pubweb-push.git`, choose
**Up to Next Major Version** from **0.2.1**, and add the `PubWebPush` product to your app target. Your app also calls
PubWeb Analytics itself, so add `https://github.com/PubWeb-ai/pubweb-analytics.git` the same way (from **0.4.0**) with
its `PubWebAnalytics` product.

Or in a `Package.swift`:

```swift
dependencies: [
    .package(url: "https://github.com/PubWeb-ai/pubweb-push.git", from: "0.2.1"),
    .package(url: "https://github.com/PubWeb-ai/pubweb-analytics.git", from: "0.4.0"),
],
targets: [
    .target(name: "MyApp", dependencies: [
        .product(name: "PubWebPush", package: "pubweb-push"),
        .product(name: "PubWebAnalytics", package: "pubweb-analytics"),
    ]),
]
```

### Set up

1. In Xcode, turn on the **Push Notifications** capability for your app target (Signing & Capabilities).
2. In the PubWeb panel, open **Apps › Push** and save your app's Apple push key (`.p8`, with its Key ID and Team ID).
3. Get your app key in **Apps › Keys** (the same key analytics uses).

```swift
import PubWebAnalytics
import PubWebPush

func application(_ application: UIApplication, didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
    PubWebPush.configure()                         // every launch, also with analytics turned off; never asks anything
    PubWeb.configure(key: "YOUR_APP_KEY")
    PubWeb.start()                                 // only after your app's own consent (PubWeb Analytics)
    application.registerForRemoteNotifications()   // every launch
    return true
}

func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
    PubWebPush.setPushToken(deviceToken)           // kept in memory only, asked again at every launch
}
```

Call `PubWebPush.configure()` at the start of every launch, before any `PubWeb.reset()`: it is the call that sends an
unregister still owed, and it lets the library see a reset. A second call does nothing.

### Permission

`requestPushPermission(provisional:)` is the only call that shows the system question. Make it in context, after your
app's own explanation:

```swift
let allowed = await PubWebPush.requestPushPermission()   // alerts, sounds and badges
// or `requestPushPermission(provisional: true)`: provisional authorization, delivered quietly, with no question
```

The answer is `true` when notifications are allowed after it (`authorized`, `provisional` or `ephemeral`). The library
reads the permission by itself at `configure`, at every foreground and after that call, and registers the device
whatever the answer, with the permission it found.

### Promotional pushes and the in-app switch

App Review Guideline 4.5.4: "Push Notifications should not be used for promotions or direct marketing purposes unless
customers have explicitly opted in to receive them via consent language displayed in your app's UI, and you provide a
method in your app for a user to opt out from receiving such messages." So:

- `PubWebPush.setPushMarketingConsent(true)` only after the person agreed to promotional pushes in your app's own
  screen; `false` when they said no; `nil` when not asked. Only `true` lets promotions reach the device. It is kept on
  the device and sent with every register; `PubWeb.reset()` deletes it.
- Give the person a switch inside your app: `PubWebPush.pushOptOut()` stops PubWeb pushes to this device, for this
  launch and the next ones; `PubWebPush.pushOptIn()` allows them again and registers at once. Neither changes analytics
  or the marketing consent. `PubWeb.optOut()` (analytics) stops push too.

### A tap on a push

Your app keeps its own `UNUserNotificationCenter` delegate. From its `didReceive`, for the default action (the tap on
the notification itself), forward what is PubWeb's:

```swift
func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                            withCompletionHandler completionHandler: @escaping () -> Void) {
    let userInfo = response.notification.request.content.userInfo
    if PubWebPush.isPubWebNotification(userInfo) {
        if response.actionIdentifier == UNNotificationDefaultActionIdentifier,
           let link = PubWebPush.notificationOpened(userInfo) {
            open(link)                             // your app's own navigation
        }
    } else {
        // your app's own code, or another SDK
    }
    completionHandler()
}
```

- `isPubWebNotification(userInfo)` is true for a push PubWeb sent: `userInfo["pw"]` has a string `d`. The library reads
  `pw` only, never the alert, the title or the body.
- `notificationOpened(userInfo)` returns at once with the push's link, or nil, and counts the open in the background.
  The link comes back when its scheme is `http`, `https` or one your app declares in `CFBundleURLTypes`; your app opens
  it. A push counts once per process; a test push from the panel counts nothing (its link still comes back).
- A counted open is posted to PubWeb and recorded as analytics' `notification_open`, once analytics has started in this
  launch. Measurement follows analytics' consent: with analytics not started in the launch, or opted out, the open is
  dropped. An open PubWeb has not answered is retried, also in a later launch, for up to 7 days.
- For a notification PubWeb did not send, keep calling analytics' own `PubWeb.notificationOpened()`; never call it for a
  PubWeb push too.

### Send a test

`PubWebPush.installId` is this install's id (nil until analytics has read its files in the launch). Show it somewhere
in a debug or settings screen of your app, then paste it in **Send test** in the PubWeb panel (Apps › Push) to send a
test push to your own phone. `PubWebPush.status` says what the library is doing (`registered`, `no_address`,
`push_opted_out`, …: the table is in [`CONTRACT.md`](CONTRACT.md#status)), and `PubWebPush.version` is this library's
version.

### Options

`PubWebPush.configure(options: .init(environment: .automatic))`: `automatic` (the default) reads `aps-environment` from
the build's provisioning profile, and a build with none (the App Store's) is `production`. Set `.sandbox` or
`.production` only for a build whose signing says otherwise. The push endpoints come from analytics' own: a build
pointed at another receiver with `PubWeb.Options(endpoint:)` sends push there too.

### Push types and interruption levels

Every PubWeb push of this version is a visible alert; PubWeb sends no background push in this version, and any other
push type is your app's own (`isPubWebNotification` is false for it). PubWeb's payload names no interruption level, so
iOS gives it the default one, `active`, which Apple describes as: "The system presents the notification immediately,
lights up the screen, and can play a sound. This is the default interruption level." PubWeb never asks for
time-sensitive or critical notifications. For background pushes, if a later version sends them, it follows Apple's
line: "don't try to send more than two or three per hour". No Notification Service Extension is needed.

### What stays on the phone

The library never writes the push address to disk, never replaces a method of your app or of the system, and never sets
your notification delegate. Its files are in `Library/Application Support/<bundle id>.pubweb-push/`, outside backups.
Disk, JSON and network stay off the main thread, and the requests go through analytics' own connection (no cookies, no
cache, no redirects).

### App Store privacy

The package ships its own privacy manifest (`PrivacyInfo.xcprivacy`), which Xcode adds to your app's privacy report. It
declares no tracking, no tracking domains and no required-reason API. In App Store Connect › **App Privacy**, add these
on top of what PubWeb Analytics declares (its README), each **linked to the user** and **not used for tracking**:

| App Store Connect data type | What the library sends | Purposes |
|---|---|---|
| Identifiers › **Device ID** | the APNs device token and the install id (`push/register`) | App Functionality; Developer's Advertising or Marketing when you send promotional pushes |
| Usage Data › **Product Interaction** | a tap on a PubWeb push (`push/interaction`) | Analytics |
| Location › **Coarse Location** | PubWeb reads the country from the IP address of the register | Analytics |

The APNs token is declared as a Device ID because it is an identifier of this app on this device, and Apple's
definition of Device ID is "such as the device's advertising identifier, or other device-level ID".

## Android

Install `implementation("ai.pubweb:push:0.2.1")` next to `ai.pubweb:analytics` and your own `firebase-messaging`
25.1.0 or later. Setup, calls and the Google Play **Data safety** answers are in [`android/README.md`](android/README.md).

## Tests

`swift test` at the root of this repository runs the iOS tests on a Mac, with fakes for analytics, the network, the
phone and the timers: nothing leaves the machine. `xcodebuild build -scheme PubWebPush -destination
'generic/platform=iOS Simulator'` builds the UIKit code. The Android tests: `cd android && ./gradlew test`. For local
development the Android build uses a checkout of `pubweb-analytics` beside this repository when there is one.

## Changes and license

Versions: [`CHANGELOG.md`](CHANGELOG.md). License: proprietary, see [`LICENSE`](LICENSE): the library may be used only
to integrate an app with the PubWeb service, under the [PubWeb Terms of Service](https://pubweb.ai/legal/terms).

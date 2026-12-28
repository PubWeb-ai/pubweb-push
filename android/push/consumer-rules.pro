# Applied to the app that depends on ai.pubweb:push.

# The runtime check for firebase-messaging 25.1.0 or later looks for these two members by name.
-keep class com.google.firebase.messaging.FirebaseMessaging {
    public com.google.android.gms.tasks.Task register();
}
-keep class com.google.firebase.messaging.FirebaseMessagingService {
    public void onRegistered(java.lang.String);
}

# An app without Firebase still builds: the library then reports provider_missing and sends nothing.
-dontwarn com.google.firebase.messaging.**
-dontwarn com.google.android.gms.tasks.**

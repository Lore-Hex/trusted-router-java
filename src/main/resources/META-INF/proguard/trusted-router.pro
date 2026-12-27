# TrustedRouter response and OAuth wire models are decoded reflectively by Gson.
# Keep their field names and members in minified Android release builds.
-keepclassmembers,allowoptimization class com.trustedrouter.models.** {
    <fields>;
}
-keepclassmembers,allowoptimization class com.trustedrouter.oauth.OAuthToken {
    <fields>;
}

# A new sealed batch needs the optional library dev.sigstore:sigstore-java. The one class that uses it is found by
# its name. An application without that library can be shrunk all the same.
-keep class com.trustedrouter.internal.batches.SigstoreLibrary {
    <init>();
}
-dontwarn dev.sigstore.**

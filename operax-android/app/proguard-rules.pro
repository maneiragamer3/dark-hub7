# OPeRaX ProGuard / R8 rules
-keep class com.operax.browser.integration.OPeRaXMediaJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.operax.browser.integration.DarkBridgeClient** { *; }
-keep class com.operax.browser.integration.MediaIntegrationManager** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# OkHttp / Okio release safety
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

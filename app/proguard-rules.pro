# Smouha Call — R8 / ProGuard Rules (v1.6.0)
# Obfuscates internal logic while keeping AndroidManifest entry points & NanoHTTPD intact.

-keep public class com.smouha.call.SmouhaCallApp
-keep public class com.smouha.call.MainActivity
-keep public class com.smouha.call.CallBridgeService
-keep public class com.smouha.call.BootReceiver

# NanoHTTPD reflection & socket server
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**

# ZXing embedded scanner
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }

# ViewBinding generated classes
-keep class com.smouha.call.databinding.* { *; }

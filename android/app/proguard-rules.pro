# Methods called from the web UI must keep their names.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep JavascriptInterface methods for FloatingWebViewCard
-keepclassmembers class com.gameagent.assistant.overlay.OverlayJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}

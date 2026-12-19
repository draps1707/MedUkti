-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
-keep class com.medukti.keyboard.MicAnimView { *; }
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-dontwarn okhttp3.**
-dontwarn okio.**

# Keep companion app rules ready if release minification (R8/ProGuard) is enabled.
-keep class net.osmand.aidlapi.** { *; }
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

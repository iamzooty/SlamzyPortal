# Project-specific ProGuard rules for slamzy-node
-keep public class com.slamzy.portal.node.daemon.SlamzyDaemonMain {
    public static void main(java.lang.String[]);
}
-keepclassmembers class com.slamzy.portal.node.daemon.SlamzyDaemonMain { *; }
-dontwarn android.app.ActivityThread
-dontwarn android.hardware.display.DisplayManagerGlobal
-dontwarn android.hardware.input.InputManagerGlobal
-dontwarn android.view.SurfaceControl
-dontwarn dalvik.system.VMRuntime
-dontwarn sun.misc.Unsafe

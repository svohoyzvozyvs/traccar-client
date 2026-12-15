# Keep LibXposed entry point and all classes in xposed package
-keep class org.traccar.client.xposed.** { *; }
-keep interface org.traccar.client.xposed.** { *; }

# Keep LibXposed service provider and binder callbacks
-keep class io.github.libxposed.service.** { *; }

# Don't warn about compileOnly LibXposed API classes
-dontwarn io.github.libxposed.api.**

# Keep KeepAlive components
-keep class org.traccar.client.keepalive.** { *; }

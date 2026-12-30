# iroh is called from native code through JNA, by name.
-keep class com.sun.jna.** { *; }
-keep class * extends com.sun.jna.** { *; }
-keep class computer.iroh.** { *; }
-dontwarn java.awt.**

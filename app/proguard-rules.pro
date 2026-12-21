# SaggaOS ProGuard / R8 rules
# Clean configuration — all legacy com.winlator.* rules removed.

-dontobfuscate
-keep class com.saggaos.app.** { *; }

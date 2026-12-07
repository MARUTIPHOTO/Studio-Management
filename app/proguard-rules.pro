# R8 / ProGuard optimization & obfuscation rules for Studio Management release builds.
# Keep rules are intentionally minimal so R8 achieves high DEX obfuscation (>25% Play Console requirement)
# while preserving runtime reflection/enum entry points safely.

# Preserve stack trace line numbers for Play Console deobfuscation while hiding original file names
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve enums used with valueOf() / .name serialization (AlarmReceiver & Firestore subscription status)
-keep enum com.example.ui.strings.AppLanguage { *; }
-keep enum com.example.data.model.SubscriptionStatus { *; }

# Keep BroadcastReceiver instantiated by Android AlarmManager / BOOT_COMPLETED
-keep class com.example.receiver.AlarmReceiver {
    public <init>();
}

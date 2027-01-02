# 任务清单 APK 的 R8 裁剪规则
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod

-keep,includedescriptorclasses class com.lifehub.app.plugins.**$$serializer { *; }
-keepclassmembers class com.lifehub.app.plugins.** {
    *** Companion;
}
-keepclasseswithmembers class com.lifehub.app.plugins.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.lifehub.plugin.memo.apk.**$$serializer { *; }
-keepclassmembers class com.lifehub.plugin.memo.apk.** {
    *** Companion;
}
-keepclasseswithmembers class com.lifehub.plugin.memo.apk.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.lifehub.pluginapi.**$$serializer { *; }
-keepclassmembers class com.lifehub.pluginapi.** {
    *** Companion;
}
-keepclasseswithmembers class com.lifehub.pluginapi.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.lifehub.app.plugin.runtime.**$$serializer { *; }
-keepclassmembers class com.lifehub.app.plugin.runtime.** {
    *** Companion;
}
-keepclasseswithmembers class com.lifehub.app.plugin.runtime.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep class com.lifehub.plugin.memo.apk.MemoApkProvider { *; }

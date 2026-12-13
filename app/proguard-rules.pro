# Extra R8 rules for the release build.
#
# Checked and needing no extra rules:
# - JNI: the native methods of dev.materialffmpeg.engine.FfmpegNative are kept by core/engine/consumer-rules.pro.
#   The native side (native/bridge) never looks up Java classes or methods by name.
#   FFmpeg's MediaCodec support (ffjni) looks up framework classes (android.media.*) only.
# - AIDL: the IEngine / IJobCallback Stub and Proxy live in the same APK and the descriptors are string constants,
#   so obfuscation is fine.
# - EngineService / MainActivity / MaterialFfmpegApp: referenced from the manifest, so AAPT keeps them.
# - kotlinx-serialization: only the JSON tree API (parseToJsonElement) is used; there are no @Serializable models.

# Keep line numbers in crash stack traces (mapping.txt restores the names)
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

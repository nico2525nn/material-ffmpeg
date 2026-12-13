# Class referenced from JNI. Its name and native method names must match the functions in
# native/bridge/bridge.c (Java_dev_materialffmpeg_engine_FfmpegNative_*), so do not rename them
-keep class dev.materialffmpeg.engine.FfmpegNative { native <methods>; }

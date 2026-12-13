# JNI から参照されるクラス。native/bridge/bridge.c の関数名 (Java_dev_materialffmpeg_engine_FfmpegNative_*) と
# 一致する必要があるので、クラス名と native メソッドの名前を変えない
-keep class dev.materialffmpeg.engine.FfmpegNative { native <methods>; }

# R8 (リリースビルド) の追加ルール。
#
# 確認済みで追加ルールが要らないもの:
# - JNI: dev.materialffmpeg.engine.FfmpegNative の native メソッドは core/engine/consumer-rules.pro で保持。
#   ネイティブ側 (native/bridge) から Java のクラス・メソッドを名前で引くことはない。
#   FFmpeg の MediaCodec 対応 (ffjni) が引くのはフレームワークのクラス (android.media.*) だけ。
# - AIDL: IEngine / IJobCallback の Stub・Proxy は同じ APK 内で使い、記述子は文字列定数なので難読化しても動く。
# - EngineService / MainActivity / MaterialFfmpegApp: マニフェストから参照されるので AAPT が保持する。
# - kotlinx-serialization: JSON ツリー API (parseToJsonElement) だけを使い、@Serializable のモデルは無い。

# クラッシュ時のスタックトレースに行番号を残す (mapping.txt で元に戻せる)
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

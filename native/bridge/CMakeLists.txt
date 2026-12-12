cmake_minimum_required(VERSION 3.22)
project(mffengine C CXX)

# ffmpeg-build/build.sh の出力
set(PREBUILT "${CMAKE_CURRENT_LIST_DIR}/../prebuilt/${ANDROID_ABI}")
if(NOT EXISTS "${PREBUILT}/fftools/ffmpeg.o")
  message(FATAL_ERROR "FFmpeg prebuilt not found for ${ANDROID_ABI}. Run: ffmpeg-build/build.sh --abi ${ANDROID_ABI}")
endif()

set(TOOL_OBJS "${PREBUILT}/fftools/ffmpeg.o" "${PREBUILT}/fftools/ffprobe.o")
set_source_files_properties(${TOOL_OBJS} PROPERTIES EXTERNAL_OBJECT TRUE GENERATED TRUE)

add_library(mffengine SHARED bridge.c ${TOOL_OBJS})
target_include_directories(mffengine PRIVATE "${PREBUILT}/include")
# x265 / zimg など C++ の静的ライブラリを含むので、C++ のドライバでリンクして libc++ を付ける
set_target_properties(mffengine PROPERTIES LINKER_LANGUAGE CXX)
target_compile_options(mffengine PRIVATE -Wall -Wextra -O2)

set(AV_LIBS avdevice avfilter avformat avcodec swresample swscale avutil)
set(AV_ARCHIVES "")
foreach(lib ${AV_LIBS})
  list(APPEND AV_ARCHIVES "${PREBUILT}/lib/lib${lib}.a")
endforeach()

# 外部ライブラリ (pkg-config --static の結果を build.sh が書き出したもの)
file(READ "${PREBUILT}/link-libs.txt" EXTRA_LIBS_RAW)
# prebuilt を作り直したら CMake の設定もやり直す (古いリンク指定をキャッシュしないように)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
  "${PREBUILT}/link-libs.txt" "${PREBUILT}/BUILDINFO")
separate_arguments(EXTRA_LIBS UNIX_COMMAND "${EXTRA_LIBS_RAW}")

# 外部ライブラリ (-lx264 等) の静的ライブラリも prebuilt/lib にある。
# 相互依存があるので libav* と一緒にグループ化してリンクする
target_link_directories(mffengine PRIVATE "${PREBUILT}/lib")
target_link_libraries(mffengine PRIVATE
  -Wl,--start-group ${AV_ARCHIVES} ${EXTRA_LIBS} -Wl,--end-group
  log android mediandk)

target_link_options(mffengine PRIVATE
  -Wl,--gc-sections
  -Wl,--exclude-libs,ALL      # libav* のシンボルは外部に公開しない
  -Wl,-z,max-page-size=16384  # 16 KB ページ (NDK r28+ では既定だが明示)
  -Wl,-Bsymbolic
  # FFmpeg 本体の DWARF は巨大 (100MB 超) なので落とす。関数名 (symtab) はクラッシュ解析用に残す
  -Wl,--strip-debug)

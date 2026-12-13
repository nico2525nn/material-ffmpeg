cmake_minimum_required(VERSION 3.22)
project(mffengine C CXX)

# Output of ffmpeg-build/build.sh
set(PREBUILT "${CMAKE_CURRENT_LIST_DIR}/../prebuilt/${ANDROID_ABI}")
if(NOT EXISTS "${PREBUILT}/fftools/ffmpeg.o")
  message(FATAL_ERROR "FFmpeg prebuilt not found for ${ANDROID_ABI}. Run: ffmpeg-build/build.sh --abi ${ANDROID_ABI}")
endif()

set(TOOL_OBJS "${PREBUILT}/fftools/ffmpeg.o" "${PREBUILT}/fftools/ffprobe.o")
set_source_files_properties(${TOOL_OBJS} PROPERTIES EXTERNAL_OBJECT TRUE GENERATED TRUE)

add_library(mffengine SHARED bridge.c ${TOOL_OBJS})
target_include_directories(mffengine PRIVATE "${PREBUILT}/include")
# Contains C++ static libraries (x265, zimg, ...), so link with the C++ driver to pull in libc++
set_target_properties(mffengine PROPERTIES LINKER_LANGUAGE CXX)
target_compile_options(mffengine PRIVATE -Wall -Wextra -O2)

set(AV_LIBS avdevice avfilter avformat avcodec swresample swscale avutil)
set(AV_ARCHIVES "")
foreach(lib ${AV_LIBS})
  list(APPEND AV_ARCHIVES "${PREBUILT}/lib/lib${lib}.a")
endforeach()

# External libraries (pkg-config --static output written by build.sh)
file(READ "${PREBUILT}/link-libs.txt" EXTRA_LIBS_RAW)
# Re-run CMake configuration when the prebuilt changes (so stale link flags are not cached)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
  "${PREBUILT}/link-libs.txt" "${PREBUILT}/BUILDINFO")
separate_arguments(EXTRA_LIBS UNIX_COMMAND "${EXTRA_LIBS_RAW}")

# The static libraries of the external libraries (-lx264, ...) are in prebuilt/lib too.
# They depend on each other, so link them in one group with libav*
target_link_directories(mffengine PRIVATE "${PREBUILT}/lib")
target_link_libraries(mffengine PRIVATE
  -Wl,--start-group ${AV_ARCHIVES} ${EXTRA_LIBS} -Wl,--end-group
  log android mediandk)

target_link_options(mffengine PRIVATE
  -Wl,--gc-sections
  -Wl,--exclude-libs,ALL      # do not export libav* symbols
  -Wl,-z,max-page-size=16384  # 16 KB pages (the default since NDK r28, but explicit)
  -Wl,-Bsymbolic
  # FFmpeg's DWARF is huge (over 100 MB), so drop it. Keep function names (symtab) for crash analysis
  -Wl,--strip-debug)

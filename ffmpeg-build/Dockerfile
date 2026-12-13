# FFmpeg と外部ライブラリを Android 向けにビルドする環境。
# NDK はイメージに含めず、docker-build.sh がホストの NDK を /opt/ndk にマウントする。
FROM ubuntu:24.04

RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      build-essential ca-certificates curl git xz-utils bzip2 unzip file \
      pkg-config cmake ninja-build nasm python3-pip \
      autoconf automake libtool gperf gettext autopoint python3 xxd \
 && rm -rf /var/lib/apt/lists/*

# fontconfig 2.18 などは新しい meson を要求するので pip で入れる (Ubuntu 24.04 の meson は 1.3)
RUN pip3 install --no-cache-dir --break-system-packages meson==1.12.1

ENV ANDROID_NDK_HOME=/opt/ndk
WORKDIR /work/ffmpeg-build

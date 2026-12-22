# Environment for building FFmpeg and its external libraries for Android.
# The NDK is not in the image; docker-build.sh mounts the host NDK at /opt/ndk.
FROM ubuntu:24.04@sha256:541f4bc68ba6724c7bbf055e3f8e9fd1be134f690a5521a22e7904249ed82f09

RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      build-essential ca-certificates curl git xz-utils bzip2 unzip file \
      pkg-config cmake ninja-build nasm python3-pip \
      autoconf automake libtool gperf gettext autopoint python3 xxd \
 && rm -rf /var/lib/apt/lists/*

# fontconfig 2.18 and others need a newer meson, so install it with pip (Ubuntu 24.04 ships meson 1.3)
RUN pip3 install --no-cache-dir --break-system-packages meson==1.12.1

ENV ANDROID_NDK_HOME=/opt/ndk
WORKDIR /work/ffmpeg-build

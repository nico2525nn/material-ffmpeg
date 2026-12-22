# shellcheck shell=bash
# Versions and hashes of the sources used for the build. Change only this file to update them.

FFMPEG_VERSION="9.1"
FFMPEG_URL="https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz"
FFMPEG_SHA256="1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433"

# NDK r28 and later align to 16 KB pages by default.
NDK_VERSION="30.0.16248370"

# Match the app's minSdk
ANDROID_API=29

# External libraries: name  URL  SHA256  (the extracted directory is detected automatically)
X264_COMMIT=b35605ace3ddf7c1a5d67a2eb553f034aef41d55   # stable branch
DEPS_SOURCES=(
  "x264    https://code.videolan.org/videolan/x264/-/archive/${X264_COMMIT}/x264-${X264_COMMIT}.tar.bz2 6eeb82934e69fd51e043bd8c5b0d152839638d1ce7aa4eea65a3fedcf83ff224"
  "x265    https://bitbucket.org/multicoreware/x265_git/downloads/x265_4.2.tar.gz 40b1ea0453e0309f0eba934e0ddf533f8f6295966679e8894e8f1c1c8d5e1210"
  "dav1d   https://downloads.videolan.org/pub/videolan/dav1d/1.5.5/dav1d-1.5.5.tar.xz ca96b1d0ba3f01f55de7231d775892b64994ba061aaeeaaa4f662a390b3abf9e"
  "svtav1  https://gitlab.com/AOMediaCodec/SVT-AV1/-/archive/v4.3.0/SVT-AV1-v4.3.0.tar.gz 95ce8fc2381ba707e65ac8b9b2e165915bfbe9cd4d2f7b0f58d64ce31bd98f6d"
  "libvpx  https://github.com/webmproject/libvpx/archive/refs/tags/v1.17.0.tar.gz 1020f184046187baa2985dbde38e0691f49c44088bca7a1842b0236c6081dc0a"
  "opus    https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz 65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1"
  "lame    https://downloads.sourceforge.net/project/lame/lame/3.100/lame-3.100.tar.gz ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e"
  "libwebp https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-1.6.0.tar.gz e4ab7009bf0629fd11982d4c2aa83964cf244cffba7347ecd39019a9e38c4564"
  "soxr    https://downloads.sourceforge.net/project/soxr/soxr-0.1.3-Source.tar.xz b111c15fdc8c029989330ff559184198c161100a59312f5dc19ddeb9b5a15889"
  "zimg    https://github.com/sekrit-twc/zimg/archive/refs/tags/release-3.0.6.tar.gz be89390f13a5c9b2388ce0f44a5e89364a20c1c57ce46d382b1fcc3967057577"
  "ogg     https://downloads.xiph.org/releases/ogg/libogg-1.3.6.tar.xz 5c8253428e181840cd20d41f3ca16557a9cc04bad4a3d04cce84808677fa1061"
  "vorbis  https://downloads.xiph.org/releases/vorbis/libvorbis-1.3.7.tar.xz b33cc4934322bcbf6efcbacf49e3ca01aadbea4114ec9589d1b1e9d20f72954b"
  # Subtitles and text rendering (libass / drawtext)
  "expat      https://github.com/libexpat/libexpat/releases/download/R_2_11_0/expat-2.11.0.tar.xz 61e7614b602201c28a189dafee78f5bceaee192bbde46a930752ff09cf5542fa"
  "freetype   https://download.savannah.gnu.org/releases/freetype/freetype-2.15.0.tar.xz 93cd47eb719c325107f2d3cf087d06299e944c3b48a40b55537302304dea1dd5"
  "fribidi    https://github.com/fribidi/fribidi/releases/download/v1.0.18/fribidi-1.0.18.tar.xz 1de5e8073d035388b71d0b2d452b1da1f8caeea8a7702997b401fe1b6250727f"
  "harfbuzz   https://github.com/harfbuzz/harfbuzz/releases/download/15.2.0/harfbuzz-15.2.0.tar.xz e2ec49090744383cdbe7df808c1cedaafba06a97be8dc4211fe546ba585f12cb"
  "fontconfig https://gitlab.freedesktop.org/api/v4/projects/890/packages/generic/fontconfig/2.18.4/fontconfig-2.18.4.tar.xz 95013637eff5f81d4871dd16cd098c273264c16d0f9f0b27cc43b81b2794bee3"
  "libunibreak https://github.com/adah1972/libunibreak/releases/download/libunibreak_8_0_1/libunibreak-8.0.1.tar.gz ac0dcc96c395bc86ff7f86f6b91d8b45bc8c39db775f3f1e73f947a11520737b"
  "libass     https://github.com/libass/libass/releases/download/0.17.5/libass-0.17.5.tar.xz 2dca25c0e0c837ddf00b52011b3f82cac1e4ddd3ad018227806b0c2288864acc"
  # DASH / network
  "libxml2    https://download.gnome.org/sources/libxml2/2.15/libxml2-2.15.4.tar.xz 98087fd181d9070724f3fbc65c7377db03038eb92bd882374daff44940138821"
  "openssl    https://github.com/openssl/openssl/releases/download/openssl-3.5.9/openssl-3.5.9.tar.gz 603f5602e2eef00d77fbd429d34dcd5822bb301757a1bc9cdb24c670f1eb859a"
  "srt        https://github.com/Haivision/srt/archive/refs/tags/v1.5.7.tar.gz 017cd1e437ef2073a4dd10ddf7b55e86bc3d6ebac0393d13bd22f6a57055d32b"
  # Filters (GPL)
  "vidstab    https://github.com/georgmartius/vid.stab/archive/refs/tags/v1.1.2.tar.gz 96db34d48a9e3aa13736a48744b56dfb76731ac9bb5193c716de8534c9fd709d"
  "rubberband https://breakfastquay.com/files/releases/rubberband-4.0.0.tar.bz2 af050313ee63bc18b35b2e064e5dce05b276aaf6d1aa2b8a82ced1fe2f8028e9"
  # Batch 3: cover FFmpeg's external codecs and filters
  "aom         https://storage.googleapis.com/aom-releases/libaom-3.15.3.tar.gz 12c01dc731ed7b5a999e28120b45bf58a002ba3435a4ba2cfbc1e084a27c9c04"
  "vvenc       https://github.com/fraunhoferhhi/vvenc/archive/refs/tags/v1.14.0.tar.gz dd43d061d59dbc0d9b9ae5b99cb40672877dd811646228938f065798939ee174"
  "kvazaar     https://github.com/ultravideo/kvazaar/releases/download/v2.3.2/kvazaar-2.3.2.tar.xz 35e506a6d2be9ae343f17787eb80fa214492b276e9c88b6e93749050ae380070"
  "xvid        https://downloads.xvid.com/downloads/xvidcore-1.3.7.tar.bz2 aeeaae952d4db395249839a3bd03841d6844843f5a4f84c271ff88f7aa1acff7"
  "theora      https://downloads.xiph.org/releases/theora/libtheora-1.2.0.tar.xz ebdf77a8f5c0a8f7a9e42323844fa09502b34eb1d1fece7b5f54da41fe2122ec"
  "openjpeg    https://github.com/uclouvain/openjpeg/archive/refs/tags/v2.5.4.tar.gz a695fbe19c0165f295a8531b1e4e855cd94d0875d2f88ec4b61080677e27188a"
  "speex       https://downloads.xiph.org/releases/speex/speex-1.2.1.tar.gz 4b44d4f2b38a370a2d98a78329fefc56a0cf93d1c1be70029217baae6628feea"
  "opencoreamr https://downloads.sourceforge.net/project/opencore-amr/opencore-amr/opencore-amr-0.1.6.tar.gz 483eb4061088e2b34b358e47540b5d495a96cd468e361050fae615b1809dc4a1"
  "voamrwbenc  https://downloads.sourceforge.net/project/opencore-amr/vo-amrwbenc/vo-amrwbenc-0.1.3.tar.gz 5652b391e0f0e296417b841b02987d3fd33e6c0af342c69542cbb016a71d9d4e"
  "lc3         https://github.com/google/liblc3/archive/refs/tags/v1.1.3.tar.gz 276752ff54ce6a77d54ec133397b9d7e71f90caf3d9afa32d8b0e891b8ecb8af"
  "aribcaption https://github.com/xqq/libaribcaption/archive/refs/tags/v1.1.2.tar.gz 649b50bde99272b97c66af2a8400163e2f84eae072d252daa26baaaf0866a1c2"
  "snappy      https://github.com/google/snappy/archive/refs/tags/1.3.1.tar.gz 893f708a0bf4b5529d555ffcee390e940e932fcf90261f682604475a76cd0247"
  "lcms2       https://github.com/mm2/Little-CMS/releases/download/lcms2.20/lcms2-2.20.tar.gz 18ff5504fa9cc8a2b1f3591180d90ead16c8a2ea78e530523b46eab70e1ca6b9"
  "vmaf        https://github.com/Netflix/vmaf/archive/refs/tags/v3.2.1.tar.gz 5df7386911bc15fd1ca783132528748d219768ae4fc5f8e0b61184f041648092"
  "mysofa      https://github.com/hoene/libmysofa/archive/refs/tags/v1.3.5.tar.gz f29508c335c83d8703f943ffc9ca783ac39aca84e851357f13a55af0f8143137"
  "chromaprint https://github.com/acoustid/chromaprint/releases/download/v1.6.2/chromaprint-1.6.2.tar.gz d54ada62c16b2db396d3251ec54fc7a58909c163131a1cfcf7fa6407dbc14360"
  "qrencode    https://github.com/fukuchi/libqrencode/archive/refs/tags/v4.1.1.tar.gz 5385bc1b8c2f20f3b91d258bf8ccc8cf62023935df2d2676b5b67049f31a049c"
  "quirc       https://github.com/dlbeer/quirc/archive/refs/tags/v1.2.tar.gz 73c12ea33d337ec38fb81218c7674f57dba7ec0570bddd5c7f7a977c0deb64c5"
  "gme         https://github.com/libgme/game-music-emu/releases/download/0.6.6/libgme-0.6.6-src.tar.gz e24407e28b0f9cff49fe725c9b5f71c0d6afd85176e907a3413188dc8dc142b7"
  "libbluray   https://download.videolan.org/pub/videolan/libbluray/1.5.0/libbluray-1.5.0.tar.xz f676408e91a5d321abf8b8d4dfdae36205c297dab5c54c3ec519639025f474a2"
)
# Build order (dependency order). Put gpl-flavor-only libraries in DEPS_GPL_ONLY
DEPS_ORDER=(ogg vorbis opus lame libwebp soxr zimg libvpx dav1d svtav1 x264 x265
            expat freetype fribidi harfbuzz fontconfig libunibreak libass libxml2 openssl srt vidstab rubberband
            aom vvenc kvazaar xvid theora openjpeg speex opencoreamr voamrwbenc lc3 aribcaption snappy
            lcms2 vmaf mysofa chromaprint qrencode quirc gme libbluray)
DEPS_GPL_ONLY=(x264 x265 vidstab rubberband xvid)

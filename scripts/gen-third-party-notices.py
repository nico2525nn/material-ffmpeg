#!/usr/bin/env python3
"""THIRD_PARTY_NOTICES.txt を作る。

ライセンスの本文は FFmpeg のビルドで展開したソース (ffmpeg-build/.cache) から取り込むので、
ffmpeg-build/docker-build.sh を一度実行してから使う。
下の DEPS の版が ffmpeg-build/versions.sh の URL と食い違っていたら失敗する (依存を更新したら DEPS も直す)。

    scripts/gen-third-party-notices.py            # THIRD_PARTY_NOTICES.txt を書き直す
    scripts/gen-third-party-notices.py --check    # 書き直さずに、最新かどうかだけ確かめる
"""
import glob
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CACHE = os.path.join(ROOT, "ffmpeg-build", ".cache")
DEPSRC = os.path.join(CACHE, "depbuild", "arm64-v8a")
FFSRC = [d for d in glob.glob(os.path.join(CACHE, "src", "ffmpeg-*")) if os.path.isdir(d)]
OUT = os.path.join(ROOT, "THIRD_PARTY_NOTICES.txt")
SOURCE_URL = "https://github.com/nico2525nn/material-ffmpeg"

# 付録に 1 回だけ載せる定型のライセンス本文: 名前 -> 取り込むファイル
STANDARD = {
    "GPL-3.0": os.path.join(ROOT, "LICENSE"),
    "GPL-2.0": "x264/*/COPYING",
    "LGPL-2.1": "fribidi/*/COPYING",
    "LGPL-2.0": "lame/*/COPYING",
    "Apache-2.0": "lc3/*/LICENSE",
    "MPL-2.0": "srt/*/LICENSE",
}

# (versions.sh の名前, 表示名, 版, ライセンス, 入手元, 本文として載せるファイル, 付録で参照する定型ライセンス)
# ファイルは "パス" か "パス|この正規表現に一致する行の手前まで"
DEPS = [
    ("x264", "x264", "b35605a (stable)", "GPL-2.0-or-later", "https://code.videolan.org/videolan/x264", [], ["GPL-2.0"]),
    ("x265", "x265", "4.2", "GPL-2.0-or-later", "https://bitbucket.org/multicoreware/x265_git", [], ["GPL-2.0"]),
    ("dav1d", "dav1d", "1.5.5", "BSD-2-Clause", "https://code.videolan.org/videolan/dav1d", ["COPYING"], []),
    ("svtav1", "SVT-AV1", "4.3.0", "BSD-3-Clause-Clear, BSD-2-Clause, AOM Patent License 1.0",
     "https://gitlab.com/AOMediaCodec/SVT-AV1", ["LICENSE.md", "LICENSE-BSD2.md", "PATENTS.md"], []),
    ("libvpx", "libvpx", "1.17.0", "BSD-3-Clause (+ 特許許諾)", "https://chromium.googlesource.com/webm/libvpx",
     ["LICENSE", "PATENTS"], []),
    ("opus", "Opus", "1.5.2", "BSD-3-Clause", "https://opus-codec.org/", ["COPYING"], []),
    ("lame", "LAME", "3.100", "LGPL-2.0-or-later", "https://lame.sourceforge.io/", [], ["LGPL-2.0"]),
    ("libwebp", "libwebp", "1.6.0", "BSD-3-Clause (+ 特許許諾)", "https://chromium.googlesource.com/webm/libwebp",
     ["COPYING", "PATENTS"], []),
    ("soxr", "SoX Resampler (soxr)", "0.1.3", "LGPL-2.1-or-later", "https://sourceforge.net/projects/soxr/",
     ["LICENCE"], ["LGPL-2.1"]),
    ("zimg", "zimg", "3.0.6", "WTFPL", "https://github.com/sekrit-twc/zimg", ["COPYING"], []),
    ("ogg", "libogg", "1.3.6", "BSD-3-Clause", "https://xiph.org/ogg/", ["COPYING"], []),
    ("vorbis", "libvorbis", "1.3.7", "BSD-3-Clause", "https://xiph.org/vorbis/", ["COPYING"], []),
    ("expat", "Expat", "2.11.0", "MIT", "https://libexpat.github.io/", ["COPYING"], []),
    ("freetype", "FreeType", "2.15.0", "FTL (FreeType License。GPL-2.0-or-later との選択制で FTL を選択)",
     "https://freetype.org/", ["LICENSE.TXT", "docs/FTL.TXT"], []),
    ("fribidi", "GNU FriBidi", "1.0.18", "LGPL-2.1-or-later", "https://github.com/fribidi/fribidi", [], ["LGPL-2.1"]),
    ("harfbuzz", "HarfBuzz", "15.2.0", "MIT-Modern-Variant (\"Old MIT\")", "https://harfbuzz.github.io/",
     ["COPYING"], []),
    ("fontconfig", "Fontconfig", "2.18.4", "HPND-sell-variant ほか (本文参照)", "https://www.freedesktop.org/wiki/Software/fontconfig/",
     ["COPYING"], []),
    ("libunibreak", "libunibreak", "8.0.1", "Zlib", "https://github.com/adah1972/libunibreak", ["LICENCE"], []),
    ("libass", "libass", "0.17.5", "ISC", "https://github.com/libass/libass", ["COPYING"], []),
    ("libxml2", "libxml2", "2.15.4", "MIT", "https://gitlab.gnome.org/GNOME/libxml2", ["Copyright"], []),
    ("openssl", "OpenSSL", "3.5.9", "Apache-2.0", "https://www.openssl.org/", [], ["Apache-2.0"]),
    ("srt", "SRT", "1.5.7", "MPL-2.0", "https://github.com/Haivision/srt", [], ["MPL-2.0"]),
    ("vidstab", "vid.stab", "1.1.2", "GPL-2.0-or-later", "https://github.com/georgmartius/vid.stab",
     ["LICENSE"], ["GPL-2.0"]),
    ("rubberband", "Rubber Band Library", "4.0.0", "GPL-2.0-or-later", "https://breakfastquay.com/rubberband/",
     [], ["GPL-2.0"]),
    ("aom", "libaom", "3.15.3", "BSD-2-Clause, AOM Patent License 1.0", "https://aomedia.googlesource.com/aom/",
     ["LICENSE", "PATENTS"], []),
    ("vvenc", "VVenC", "1.14.0", "BSD-3-Clause-Clear", "https://github.com/fraunhoferhhi/vvenc", ["LICENSE.txt"], []),
    ("kvazaar", "Kvazaar", "2.3.2", "BSD-3-Clause", "https://github.com/ultravideo/kvazaar", ["LICENSE"], []),
    ("xvid", "Xvid", "1.3.7", "GPL-2.0-or-later", "https://www.xvid.com/", [], ["GPL-2.0"]),
    ("theora", "libtheora", "1.2.0", "BSD-3-Clause", "https://www.theora.org/", ["COPYING", "LICENSE"], []),
    ("openjpeg", "OpenJPEG", "2.5.4", "BSD-2-Clause", "https://www.openjpeg.org/", ["LICENSE"], []),
    ("speex", "Speex", "1.2.1", "BSD-3-Clause", "https://www.speex.org/", ["COPYING"], []),
    ("opencoreamr", "opencore-amr", "0.1.6", "Apache-2.0", "https://sourceforge.net/projects/opencore-amr/",
     [], ["Apache-2.0"]),
    ("voamrwbenc", "vo-amrwbenc", "0.1.3", "Apache-2.0", "https://sourceforge.net/projects/opencore-amr/",
     [r"NOTICE|^\s*Apache License\s*$"], ["Apache-2.0"]),
    ("lc3", "liblc3", "1.1.3", "Apache-2.0", "https://github.com/google/liblc3", [], ["Apache-2.0"]),
    ("aribcaption", "libaribcaption", "1.1.2", "MIT", "https://github.com/xqq/libaribcaption", ["LICENSE"], []),
    ("snappy", "Snappy", "1.3.1", "BSD-3-Clause", "https://github.com/google/snappy", ["COPYING"], []),
    ("lcms2", "Little CMS", "2.20", "MIT", "https://www.littlecms.com/", ["LICENSE"], []),
    ("vmaf", "libvmaf", "3.2.1", "BSD-2-Clause-Patent", "https://github.com/Netflix/vmaf", ["LICENSE"], []),
    ("mysofa", "libmysofa", "1.3.5", "BSD-3-Clause", "https://github.com/hoene/libmysofa", ["LICENSE"], []),
    ("chromaprint", "Chromaprint", "1.6.2", "MIT (同梱の kissfft は BSD-3-Clause)", "https://acoustid.org/chromaprint",
     ["LICENSE.md", "src/3rdparty/kissfft/COPYING"], ["LGPL-2.1"]),
    ("qrencode", "libqrencode", "4.1.1", "LGPL-2.1-or-later", "https://fukuchi.org/works/qrencode/", [], ["LGPL-2.1"]),
    ("quirc", "quirc", "1.2", "ISC", "https://github.com/dlbeer/quirc", ["LICENSE"], []),
    ("gme", "Game Music Emu", "0.6.6", "LGPL-2.1-or-later (YM2612 は Nuked OPN2 = LGPL を使用)",
     "https://github.com/libgme/game-music-emu", [], ["LGPL-2.1"]),
    ("libbluray", "libbluray", "1.5.0", "LGPL-2.1-or-later", "https://www.videolan.org/developers/libbluray.html",
     [], ["LGPL-2.1"]),
]

# アプリ (Kotlin) 側の依存。gradle/libs.versions.toml のキー -> 表示名
ANDROID_LIBS = [
    ("kotlin", "Kotlin 標準ライブラリ"),
    ("coroutines", "kotlinx.coroutines"),
    ("serialization", "kotlinx.serialization"),
    ("coreKtx", "AndroidX Core"),
    ("activityCompose", "AndroidX Activity"),
    ("lifecycle", "AndroidX Lifecycle"),
    ("composeBom", "Jetpack Compose (BOM。UI / Foundation / Material 3 / Material Icons / graphics-path)"),
]

RULE = "=" * 78
SUB = "-" * 78


def read(path):
    with open(path, encoding="utf-8", errors="replace") as f:
        return f.read().replace("\r\n", "\n").rstrip() + "\n"


def one(pattern):
    hits = sorted(glob.glob(pattern if os.path.isabs(pattern) else os.path.join(DEPSRC, pattern)))
    if not hits:
        sys.exit(f"見つからない: {pattern} (ffmpeg-build/docker-build.sh でソースを展開してから実行する)")
    return hits[0]


def dep_file(name, spec):
    path, _, stop = spec.partition("|")
    text = read(one(os.path.join(DEPSRC, name, "*", path)))
    if stop:
        out = []
        for line in text.splitlines():
            if re.match(stop, line):
                break
            out.append(line)
        text = "\n".join(out).rstrip() + "\n"
    return path, text


def check_versions():
    with open(os.path.join(ROOT, "ffmpeg-build", "versions.sh"), encoding="utf-8") as f:
        sh = f.read()
    urls = dict(re.findall(r'^\s*"(\S+)\s+(\S+)\s+[0-9a-f]{64}"', sh, re.M))
    order = re.search(r"DEPS_ORDER=\(([^)]*)\)", sh).group(1).split()
    names = [d[0] for d in DEPS]
    if sorted(order) != sorted(names):
        sys.exit(f"versions.sh の DEPS_ORDER と食い違い: 足りない {set(order) - set(names)} / 余分 {set(names) - set(order)}")
    commit = re.search(r"X264_COMMIT=(\w+)", sh).group(1)
    for name, _, version, *_ in DEPS:
        v = version.split()[0]
        url = urls[name].replace("${X264_COMMIT}", commit)
        if v not in url:
            sys.exit(f"{name}: 版 {v} が versions.sh の URL ({url}) に無い")
    return re.search(r'FFMPEG_VERSION="([^"]+)"', sh).group(1), len(order)


def toml_versions():
    with open(os.path.join(ROOT, "gradle", "libs.versions.toml"), encoding="utf-8") as f:
        return dict(re.findall(r'^(\w+)\s*=\s*"([^"]+)"', f.read(), re.M))


def main():
    ffmpeg_version, count = check_versions()
    toml = toml_versions()
    o = []
    w = o.append

    w("Material FFmpeg — 同梱しているソフトウェアとライセンス (THIRD_PARTY_NOTICES)")
    w(RULE)
    w("")
    w("このファイルは scripts/gen-third-party-notices.py で生成している。直接編集しないこと。")
    w("")
    w("■ 本アプリのライセンス")
    w("")
    w("Material FFmpeg は GNU General Public License バージョン 3 (GPL-3.0) で配布する。")
    w("本文は末尾の付録「GPL-3.0」(リポジトリの LICENSE と同じもの) を参照。")
    w("")
    w(f"アプリ内のネイティブライブラリ libmffengine.so は、FFmpeg {ffmpeg_version} と下表の外部ライブラリ {count} 本を")
    w("静的にリンクしたもの。FFmpeg は --enable-gpl --enable-version3 で構成しているので、")
    w("libmffengine.so 全体には GPL-3.0 (or later) が適用される。")
    w("--enable-nonfree は使っておらず、libfdk-aac など GPL と両立しないライブラリは含まない。")
    w("zlib など Android 本体に含まれるシステムライブラリは、端末のものを動的にリンクしていて同梱していない。")
    w("")
    w("■ ソースコードの入手方法")
    w("")
    w("このアプリの完全なソースコード (アプリ、JNI ブリッジ native/bridge、FFmpeg と外部ライブラリの")
    w("ビルドスクリプト ffmpeg-build/ 一式) は、次のリポジトリで公開している。APK と同じ版のソースは、")
    w("リリースと同じ名前のタグ (例: v0.1.0) にある。")
    w("")
    w(f"    {SOURCE_URL}")
    w("")
    w("FFmpeg と外部ライブラリのソースは、下表の版を ffmpeg-build/versions.sh に記載した URL から取得し、")
    w("SHA-256 で検証してから、ffmpeg-build/ のスクリプト (と patches/) のとおりにビルドしている。")
    w("")
    w("■ 一覧")
    w("")
    rows = [("FFmpeg", ffmpeg_version, "GPL-3.0-or-later (この構成の場合。本体は LGPL-2.1-or-later)", "https://ffmpeg.org/")]
    rows += [(d[1], d[2], d[3], d[4]) for d in DEPS]
    rows.append(("LLVM libc++ / libc++abi (NDK r30 に同梱、静的リンク)", "NDK " + toml.get("ndk", "?"),
                 "Apache-2.0 WITH LLVM-exception", "https://libcxx.llvm.org/"))
    for key, label in ANDROID_LIBS:
        rows.append((label, toml[key], "Apache-2.0", "https://developer.android.com/jetpack/androidx"
                     if not key.startswith(("kotlin", "coroutines", "serialization")) else "https://kotlinlang.org/"))
    for i, (name, ver, lic, url) in enumerate(rows, 1):
        w(f"{i:>2}. {name} {ver}")
        w(f"    ライセンス: {lic}")
        w(f"    入手元:     {url}")
    w("")
    w("Apache-2.0 の依存 (OpenSSL / opencore-amr / vo-amrwbenc / liblc3 / AndroidX / Kotlin) は、")
    w("GPL-3.0 と組み合わせて配布できる (GPL-2.0 とは両立しないため --enable-version3 で構成している)。")
    w("")

    w(RULE)
    w("■ 各ライブラリの著作権表示とライセンス本文")
    w(RULE)
    w("")
    w(f"FFmpeg {ffmpeg_version}")
    w(SUB)
    w(read(one(os.path.join(FFSRC[0], "LICENSE.md"))))
    w("FFmpeg の GPL / LGPL の本文は付録「GPL-3.0」「GPL-2.0」「LGPL-2.1」を参照。")
    w("")
    for name, label, version, lic, _, files, refs in DEPS:
        w(f"{label} {version} — {lic}")
        w(SUB)
        for spec in files:
            path, text = dep_file(name, spec)
            if len(files) > 1:
                w(f"[{path}]")
            w(text)
        if refs:
            w("ライセンス本文は付録「" + "」「".join(refs) + "」を参照。")
            w("")
        w("")

    w(RULE)
    w("■ 付録: ライセンス本文")
    w(RULE)
    for name, src in STANDARD.items():
        w("")
        w(f"付録「{name}」")
        w(SUB)
        w(read(one(src)))

    text = "\n".join(o).rstrip() + "\n"
    if "--check" in sys.argv:
        current = read(OUT) if os.path.exists(OUT) else ""
        if current != text:
            sys.exit("THIRD_PARTY_NOTICES.txt が古い: scripts/gen-third-party-notices.py を実行する")
        print("THIRD_PARTY_NOTICES.txt は最新")
        return
    with open(OUT, "w", encoding="utf-8") as f:
        f.write(text)
    print(f"wrote {os.path.relpath(OUT, ROOT)} ({len(text.encode())} bytes, {text.count(chr(10))} lines)")


if __name__ == "__main__":
    main()

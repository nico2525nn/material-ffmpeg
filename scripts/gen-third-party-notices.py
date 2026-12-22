#!/usr/bin/env python3
"""Generates THIRD_PARTY_NOTICES.txt.

The license texts are taken from the sources extracted by the FFmpeg build (ffmpeg-build/.cache),
so run ffmpeg-build/docker-build.sh once before using this.
Fails when a version in DEPS below does not match the URL in ffmpeg-build/versions.sh
(update DEPS whenever a dependency changes).

    scripts/gen-third-party-notices.py            # rewrite THIRD_PARTY_NOTICES.txt
    scripts/gen-third-party-notices.py --check    # only check that it is up to date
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

# Standard license texts printed once in the appendix: name -> file to include
STANDARD = {
    "GPL-3.0": os.path.join(ROOT, "LICENSE"),
    "GPL-2.0": "x264/*/COPYING",
    "LGPL-2.1": "fribidi/*/COPYING",
    "LGPL-2.0": "lame/*/COPYING",
    "Apache-2.0": "lc3/*/LICENSE",
    "MPL-2.0": "srt/*/LICENSE",
}

# (name in versions.sh, display name, version, license, homepage, files to include verbatim, standard licenses in the appendix)
# A file is "path" or "path|stop before the first line matching this regex"
DEPS = [
    ("x264", "x264", "b35605a (stable)", "GPL-2.0-or-later", "https://code.videolan.org/videolan/x264", [], ["GPL-2.0"]),
    ("x265", "x265", "4.2", "GPL-2.0-or-later", "https://bitbucket.org/multicoreware/x265_git", [], ["GPL-2.0"]),
    ("dav1d", "dav1d", "1.5.5", "BSD-2-Clause", "https://code.videolan.org/videolan/dav1d", ["COPYING"], []),
    ("svtav1", "SVT-AV1", "4.3.0", "BSD-3-Clause-Clear, BSD-2-Clause, AOM Patent License 1.0",
     "https://gitlab.com/AOMediaCodec/SVT-AV1", ["LICENSE.md", "LICENSE-BSD2.md", "PATENTS.md"], []),
    ("libvpx", "libvpx", "1.17.0", "BSD-3-Clause (+ patent grant)", "https://chromium.googlesource.com/webm/libvpx",
     ["LICENSE", "PATENTS"], []),
    ("opus", "Opus", "1.5.2", "BSD-3-Clause", "https://opus-codec.org/", ["COPYING"], []),
    ("lame", "LAME", "3.100", "LGPL-2.0-or-later", "https://lame.sourceforge.io/", [], ["LGPL-2.0"]),
    ("libwebp", "libwebp", "1.6.0", "BSD-3-Clause (+ patent grant)", "https://chromium.googlesource.com/webm/libwebp",
     ["COPYING", "PATENTS"], []),
    ("soxr", "SoX Resampler (soxr)", "0.1.3", "LGPL-2.1-or-later", "https://sourceforge.net/projects/soxr/",
     ["LICENCE"], ["LGPL-2.1"]),
    ("zimg", "zimg", "3.0.6", "WTFPL", "https://github.com/sekrit-twc/zimg", ["COPYING"], []),
    ("ogg", "libogg", "1.3.6", "BSD-3-Clause", "https://xiph.org/ogg/", ["COPYING"], []),
    ("vorbis", "libvorbis", "1.3.7", "BSD-3-Clause", "https://xiph.org/vorbis/", ["COPYING"], []),
    ("expat", "Expat", "2.11.0", "MIT", "https://libexpat.github.io/", ["COPYING"], []),
    ("freetype", "FreeType", "2.15.0", "FTL (FreeType License; dual-licensed with GPL-2.0-or-later, FTL chosen)",
     "https://freetype.org/", ["LICENSE.TXT", "docs/FTL.TXT"], []),
    ("fribidi", "GNU FriBidi", "1.0.18", "LGPL-2.1-or-later", "https://github.com/fribidi/fribidi", [], ["LGPL-2.1"]),
    ("harfbuzz", "HarfBuzz", "15.2.0", "MIT-Modern-Variant (\"Old MIT\")", "https://harfbuzz.github.io/",
     ["COPYING"], []),
    ("fontconfig", "Fontconfig", "2.18.4", "HPND-sell-variant and others (see the text)", "https://www.freedesktop.org/wiki/Software/fontconfig/",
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
    ("chromaprint", "Chromaprint", "1.6.2", "MIT (the bundled kissfft is BSD-3-Clause)", "https://acoustid.org/chromaprint",
     ["LICENSE.md", "src/3rdparty/kissfft/COPYING"], ["LGPL-2.1"]),
    ("qrencode", "libqrencode", "4.1.1", "LGPL-2.1-or-later", "https://fukuchi.org/works/qrencode/", [], ["LGPL-2.1"]),
    ("quirc", "quirc", "1.2", "ISC", "https://github.com/dlbeer/quirc", ["LICENSE"], []),
    ("gme", "Game Music Emu", "0.6.6", "LGPL-2.1-or-later (uses the LGPL Nuked OPN2 YM2612 emulator)",
     "https://github.com/libgme/game-music-emu", [], ["LGPL-2.1"]),
    ("libbluray", "libbluray", "1.5.0", "LGPL-2.1-or-later", "https://www.videolan.org/developers/libbluray.html",
     [], ["LGPL-2.1"]),
]

# Third-party code inside the libraries above, as far as it is compiled in: (names in DEPS, display name, license, file)
# "#header" takes the first comment with a copyright notice instead of the whole file
BUNDLED = [
    (["libbluray"], "libudfread", "LGPL-2.1-or-later", None),
    (["vmaf"], "LIBSVM", "BSD-3-Clause", "libvmaf/src/svm.h#header"),
    (["vmaf"], "iqa (Tom Distler)", "BSD-3-Clause", "libvmaf/src/feature/iqa/convolve.c#header"),
    (["vmaf"], "PSNR-HVS (Xiph.Org, from Daala)", "BSD-2-Clause", "libvmaf/src/feature/third_party/xiph/psnr_hvs.c#header"),
    (["svtav1", "aom"], "FAST corner detection (fastfeat)", "BSD-3-Clause", "third_party/fastfeat/LICENSE"),
    (["svtav1"], "Safe String Library", "MIT", "third_party/safestringlib/LICENSE"),
    (["aom"], "vector (Peter Goldsborough)", "MIT", "third_party/vector/LICENSE"),
    (["libvpx", "aom"], "libyuv", "BSD-3-Clause", "third_party/libyuv/LICENSE"),
    (["libvpx", "aom"], "x86inc (from x264)", "ISC", "third_party/x86inc/LICENSE"),
    (["vvenc"], "SIMD Everywhere (SIMDe)", "MIT", "thirdparty/simde/COPYING"),
    (["vvenc"], "JSON for Modern C++", "MIT", "thirdparty/nlohmann_json/LICENSE.MIT"),
    (["rubberband"], "KISS FFT", "BSD-3-Clause", "src/ext/kissfft/COPYING"),
    (["rubberband"], "Speex resampler", "BSD-3-Clause", "src/ext/speex/COPYING"),
    (["rubberband"], "neon_mathfun / sse_mathfun (Julien Pommier)", "Zlib", "src/ext/pommier/neon_mathfun.h#header"),
    (["opus"], "KISS FFT (in CELT)", "BSD-2-Clause", "celt/kiss_fft.c#header"),
    (["speex"], "KISS FFT (in Speex)", "BSD-3-Clause", "libspeex/kiss_fft.c#header"),
    (["speex", "vorbis"], "LPC code from GSM 06.10", "TU-Berlin-2.0", "libspeex/lpc.c#header"),
    (["mysofa"], "kdtree", "BSD-3-Clause", "src/hrtf/kdtree.h#header"),
    (["mysofa"], "Speex resampler (in libmysofa)", "BSD-3-Clause", "src/resampler/speex_resampler.c#header"),
    (["gme"], "emu2413", "MIT", "gme/ext/LICENSE"),
    (["srt"], "UDT", "BSD-3-Clause", "srtcore/epoll.cpp#header|University of Illinois"),
    (["srt"], "MD5 (L. Peter Deutsch)", "Zlib", "srtcore/md5.cpp#header"),
    (["soxr"], "PFFFT / FFTPACK", "FFTPACK license", "src/pffft.h#header"),
    (["libass"], "strtod", "ISC-style (University of California, Sun Microsystems)", "libass/ass_strtod.c#header"),
    (["libxml2"], "timsort (Christopher Swenson)", "MIT", "timsort.h#header"),
    (["freetype"], "BDF driver", "MIT", "src/bdf/bdflib.c#header"),
    (["harfbuzz"], "Tables generated from Microsoft's USE data", "MIT", "src/ms-use/COPYING"),
]

# Dependencies of the app (Kotlin) side: key in gradle/libs.versions.toml -> display name
ANDROID_LIBS = [
    ("kotlin", "Kotlin standard library"),
    ("coroutines", "kotlinx.coroutines"),
    ("serialization", "kotlinx.serialization"),
    ("coreKtx", "AndroidX Core"),
    ("activityCompose", "AndroidX Activity"),
    ("lifecycle", "AndroidX Lifecycle"),
    ("composeBom", "Jetpack Compose (BOM: UI / Foundation / Material 3 / Material Icons / graphics-path)"),
]

RULE = "=" * 78
SUB = "-" * 78


def read(path):
    with open(path, encoding="utf-8", errors="replace") as f:
        return f.read().replace("\r\n", "\n").rstrip() + "\n"


def one(pattern):
    hits = sorted(glob.glob(pattern if os.path.isabs(pattern) else os.path.join(DEPSRC, pattern)))
    if not hits:
        sys.exit(f"not found: {pattern} (run ffmpeg-build/docker-build.sh to extract the sources first)")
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


def header(path, marker):
    """The first comment of a source file that contains the marker"""
    comments = re.findall(r"/\*.*?\*/|(?:^[ \t]*//.*\n)+", read(path), re.S | re.M)
    hit = next((c for c in comments if marker.lower() in c.lower()), None)
    if hit is None:
        sys.exit(f"no comment with {marker!r} in {path}")
    lines = [re.sub(r"^\s*(/\*+|\*+/|\*(?=\s|$)|//)?\s?", "", line) for line in hit.splitlines()]
    return "\n".join(re.sub(r"\s*\*+/\s*$", "", line).rstrip() for line in lines).strip() + "\n"


def bundled_text(name, spec):
    spec, _, marker = spec.partition("|")
    path, _, part = spec.partition("#")
    path = one(os.path.join(DEPSRC, name, "*", path))
    return header(path, marker or "copyright") if part else read(path)


def check_versions():
    with open(os.path.join(ROOT, "ffmpeg-build", "versions.sh"), encoding="utf-8") as f:
        sh = f.read()
    urls = dict(re.findall(r'^\s*"(\S+)\s+(\S+)\s+[0-9a-f]{64}"', sh, re.M))
    order = re.search(r"DEPS_ORDER=\(([^)]*)\)", sh).group(1).split()
    names = [d[0] for d in DEPS]
    if sorted(order) != sorted(names):
        sys.exit(f"does not match DEPS_ORDER in versions.sh: missing {set(order) - set(names)} / extra {set(names) - set(order)}")
    commit = re.search(r"X264_COMMIT=(\w+)", sh).group(1)
    for name, _, version, *_ in DEPS:
        v = version.split()[0]
        url = urls[name].replace("${X264_COMMIT}", commit)
        if v not in url:
            sys.exit(f"{name}: version {v} is not in the versions.sh URL ({url})")
    return re.search(r'FFMPEG_VERSION="([^"]+)"', sh).group(1), len(order)


def toml_versions():
    with open(os.path.join(ROOT, "gradle", "libs.versions.toml"), encoding="utf-8") as f:
        return dict(re.findall(r'^(\w+)\s*=\s*"([^"]+)"', f.read(), re.M))


def main():
    ffmpeg_version, count = check_versions()
    toml = toml_versions()
    o = []
    w = o.append

    w("Material FFmpeg — Third-party software and licenses (THIRD_PARTY_NOTICES)")
    w(RULE)
    w("")
    w("This file is generated by scripts/gen-third-party-notices.py. Do not edit it by hand.")
    w("")
    w("* License of this app")
    w("")
    w("Material FFmpeg is distributed under the GNU General Public License version 3 (GPL-3.0).")
    w("See the appendix \"GPL-3.0\" at the end (the same text as LICENSE in the repository).")
    w("")
    w(f"The native library in the app, libmffengine.so, statically links FFmpeg {ffmpeg_version} and the {count}")
    w("external libraries listed below. FFmpeg is configured with --enable-gpl --enable-version3,")
    w("so libmffengine.so as a whole is covered by GPL-3.0 (or later).")
    w("--enable-nonfree is not used, and no GPL-incompatible library such as libfdk-aac is included.")
    w("System libraries that are part of Android, such as zlib, are linked dynamically from the device")
    w("and are not bundled.")
    w("")
    w("* Getting the source code")
    w("")
    w("The complete source code of this app (the app, the JNI bridge native/bridge, and the build")
    w("scripts for FFmpeg and the external libraries in ffmpeg-build/) is published in the repository")
    w("below. The source matching an APK is at the tag named after the release (e.g. v0.2.2).")
    w("")
    w(f"    {SOURCE_URL}")
    w("")
    w("The sources of FFmpeg and the external libraries are the versions listed below, downloaded from")
    w("the URLs in ffmpeg-build/versions.sh, verified with SHA-256, and built exactly as the scripts")
    w("(and patches/) in ffmpeg-build/ describe.")
    w("")
    w("* List")
    w("")
    rows = [("FFmpeg", ffmpeg_version, "GPL-3.0-or-later (in this configuration; FFmpeg itself is LGPL-2.1-or-later)", "https://ffmpeg.org/")]
    rows += [(d[1], d[2], d[3], d[4]) for d in DEPS]
    rows.append(("LLVM libc++ / libc++abi (shipped with NDK r30, linked statically)", "NDK " + toml.get("ndk", "?"),
                 "Apache-2.0 WITH LLVM-exception", "https://libcxx.llvm.org/"))
    for key, label in ANDROID_LIBS:
        rows.append((label, toml[key], "Apache-2.0", "https://developer.android.com/jetpack/androidx"
                     if not key.startswith(("kotlin", "coroutines", "serialization")) else "https://kotlinlang.org/"))
    for i, (name, ver, lic, url) in enumerate(rows, 1):
        w(f"{i:>2}. {name} {ver}")
        w(f"    License:  {lic}")
        w(f"    Homepage: {url}")
    w("")
    w("Some of these libraries contain code of other projects:")
    w("")
    labels = {d[0]: d[1] for d in DEPS}
    for names, label, lic, _ in BUNDLED:
        w(f"  - {label} ({lic}), in {', '.join(labels[n] for n in names)}")
    w("")
    w("The Apache-2.0 dependencies (OpenSSL / opencore-amr / vo-amrwbenc / liblc3 / AndroidX / Kotlin)")
    w("can be distributed together with GPL-3.0 code (they are incompatible with GPL-2.0, hence")
    w("--enable-version3).")
    w("")

    w(RULE)
    w("* Copyright notices and license texts of each library")
    w(RULE)
    w("")
    w(f"FFmpeg {ffmpeg_version}")
    w(SUB)
    w(read(one(os.path.join(FFSRC[0], "LICENSE.md"))))
    w("For the GPL / LGPL texts of FFmpeg, see the appendices \"GPL-3.0\", \"GPL-2.0\" and \"LGPL-2.1\".")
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
            w("For the license text, see the appendix " + ", ".join(f'"{r}"' for r in refs) + ".")
            w("")
        w("")

    w(RULE)
    w("* Code of other projects inside these libraries")
    w(RULE)
    w("")
    for names, label, lic, spec in BUNDLED:
        w(f"{label} — {lic} (in {', '.join(labels[n] for n in names)})")
        w(SUB)
        w(bundled_text(names[0], spec) if spec else 'For the license text, see the appendix "LGPL-2.1".\n')
        w("")

    w(RULE)
    w("* Appendix: license texts")
    w(RULE)
    for name, src in STANDARD.items():
        w("")
        w(f"Appendix \"{name}\"")
        w(SUB)
        w(read(one(src)))

    text = "\n".join(o).rstrip() + "\n"
    if "--check" in sys.argv:
        current = read(OUT) if os.path.exists(OUT) else ""
        if current != text:
            sys.exit("THIRD_PARTY_NOTICES.txt is outdated: run scripts/gen-third-party-notices.py")
        print("THIRD_PARTY_NOTICES.txt is up to date")
        return
    with open(OUT, "w", encoding="utf-8") as f:
        f.write(text)
    print(f"wrote {os.path.relpath(OUT, ROOT)} ({len(text.encode())} bytes, {text.count(chr(10))} lines)")


if __name__ == "__main__":
    main()

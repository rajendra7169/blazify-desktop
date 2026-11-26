#!/bin/bash
# Blazify Project (C) 2026
# Licensed under GPL-3.0
#
# Gathers the audio library, the parts of it a music player uses, and every
# library those parts need, into one folder that works wherever it is put.
#
# Run inside a Debian 12 container by build-appimage.sh rather than by hand.
# Debian 12 is old enough that what it builds loads on any desktop
# distribution from the last few years, and new enough to have a current
# release of the library itself.
#
#   collect-audio.sh <output folder> [owner uid:gid]
set -euo pipefail

OUT=${1:?where to put the audio folder}
OWNER=${2:-}

export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq --no-install-recommends \
    libvlc5 libvlccore9 libvlc-bin vlc-plugin-base patchelf >/dev/null

LIB=/usr/lib/x86_64-linux-gnu
SRC=$LIB/vlc/plugins

rm -rf "${OUT:?}"/*
mkdir -p "$OUT/plugins"

cp -L "$LIB/libvlc.so.5" "$LIB/libvlccore.so.9" "$OUT/"
# The names the player's loader asks for first.
ln -sf libvlc.so.5 "$OUT/libvlc.so"
ln -sf libvlccore.so.9 "$OUT/libvlccore.so"

# Everything a music player reaches for, and nothing it doesn't: reading a
# stream or a file, taking it apart, decoding it, levelling and equalising it,
# and handing it to the sound system. The video folders are there for the
# Video look, which takes its pictures as plain frames.
wanted="access audio_filter audio_mixer audio_output codec demux misc packetizer
        stream_filter video_chroma video_output logger keystore"

# Encoders, subtitle and teletext renderers, disc and capture devices, network
# shares and remote desktops, and the catch-all reader for unusual containers.
# A music player never opens one, and between them they would pull in most of
# a desktop's worth of libraries.
unwanted='x264|x265|x26410b|shine|twolame|theora|schroedinger|kate|libass|zvbi|aribsub|
subsdec|subsusf|substx3g|svcdsub|cvdsub|dvbsub|scte|stl_|textst|ttml|webvtt|cc_plugin|
svgdec|sdl_image|xwd|cdg|oggspots|telx|spudec|t140|rtpvideo|
dvdnav|dvdread|bluray|vcd|cdda|dc1394|dv1394|v4l2|linsys|dtv|decklink|shm|screen|
xcb|vnc|rdp|smb|nfs|sftp|satip|srt|rist|dsm|upnp|mtp|jack|sndio|oss|
libavio|avformat|vaapi|vdpau|chromecast|notify|lua|gnome|kwallet|secret|
spatialaudio|ladspa|mod_plugin|sid_plugin|gme|libxml_plugin|
mux|stream_out|access_output'
unwanted=$(echo "$unwanted" | tr -d '\n')

for group in $wanted; do
    [ -d "$SRC/$group" ] || continue
    mkdir -p "$OUT/plugins/$group"
    for plugin in "$SRC/$group"/*.so; do
        name=$(basename "$plugin")
        if [ "$group" = video_output ] && [ "$name" != libvmem_plugin.so ]; then continue; fi
        if echo "$name" | grep -qE "$unwanted"; then continue; fi
        cp -L "$plugin" "$OUT/plugins/$group/"
    done
done

# Libraries every desktop has, that must match the machine rather than travel
# with the program: the C library and its loader, the graphics drivers' entry
# points, the display connection, and the sound systems, whose configuration
# and server belong to the machine. Bundling any of these is how a portable
# program breaks on somebody else's computer.
#
# The second half is the toolkit layer every desktop also has. A library is
# loaded once per process under its name, so an older bundled copy would be
# handed to the machine's own toolkit too the first time a file dialog opened,
# and the toolkit would find functions missing. The machine's copy is newer and
# serves an older caller perfectly well; the other way round does not hold.
# The picture library for vector images is here too: the video decoder names
# it, every desktop draws its icons with it, and bundling it would carry a
# whole text-handling stack along. On a machine without it only the video
# decoder stays unloaded, and songs still play through their own decoders.
system_only='^(ld-linux.*|libc|libm|libdl|libpthread|librt|libresolv|libutil|libanl|libmvec|
libnsl|libBrokenLocale|libthread_db|libgcc_s|libstdc\+\+|libz|
libGL|libGLX|libEGL|libGLdispatch|libOpenGL|libGLESv2|libdrm|libgbm|libglapi|
libX11|libX11-xcb|libxcb.*|libXau|libXdmcp|libXext|libXrender|libXfixes|libXi|libXrandr|
libwayland-.*|libxkbcommon|
libasound|libpulse|libpulse-simple|libpulsecommon.*|libjack|libpipewire.*|
libdbus-1|libsystemd|libudev|libuuid|libcom_err|libgpg-error|libp11-kit|
libfontconfig|libfreetype|libharfbuzz|libexpat|
libglib-2\.0|libgobject-2\.0|libgio-2\.0|libgmodule-2\.0|libgthread-2\.0|
libcairo|libcairo-gobject|libpango-1\.0|libpangocairo-1\.0|libpangoft2-1\.0|libpixman-1|
libgdk_pixbuf-2\.0|libfribidi|libgraphite2|libthai|libdatrie|libpng16|libffi|libpcre2-8|
libmount|libblkid|libselinux|libbz2|liblzma|libzstd|libbrotli.*|librsvg-2)\.so'
system_only=$(echo "$system_only" | tr -d '\n')

# Follow every library each kept file names, and the libraries those name,
# copying in all but the machine's own. Only the names a file asks for itself
# are followed — what a machine-provided library needs is the machine's
# business, and following it would bundle that library's whole family anyway.
needed_by() {
    local file=$1 map soname
    map=$(ldd "$file" 2>/dev/null)
    for soname in $(patchelf --print-needed "$file"); do
        echo "$soname $(awk -v n="$soname" '$1 == n && $3 ~ /^\// { print $3 }' <<<"$map")"
    done
}

declare -A seen
queue=("$OUT/libvlc.so.5" "$OUT/libvlccore.so.9")
while IFS= read -r -d '' plugin; do queue+=("$plugin"); done \
    < <(find "$OUT/plugins" -name '*.so' -print0)

missing=0
while [ ${#queue[@]} -gt 0 ]; do
    file=${queue[0]}
    queue=("${queue[@]:1}")
    while read -r soname path; do
        [ -n "$path" ] || continue
        if echo "$soname" | grep -qE "$system_only"; then continue; fi
        [ -n "${seen[$soname]:-}" ] && continue
        seen[$soname]=1
        if [ ! -e "$OUT/$soname" ]; then
            cp -L "$path" "$OUT/$soname"
            queue+=("$OUT/$soname")
        fi
    done < <(needed_by "$file")
    if ldd "$file" 2>/dev/null | grep -q 'not found'; then
        echo "unresolved: $file" >&2
        ldd "$file" | grep 'not found' >&2
        missing=1
    fi
done
[ $missing -eq 0 ] || { echo "some libraries could not be found" >&2; exit 1; }

# Each file finds the others beside it, wherever the folder ends up, rather than
# through a search path set for the whole program — which would also be handed
# to every browser or helper the program starts, and break them.
for so in "$OUT"/*.so*; do
    [ -L "$so" ] && continue
    patchelf --set-rpath '$ORIGIN' "$so"
done
find "$OUT/plugins" -name '*.so' -exec patchelf --set-rpath '$ORIGIN/../..' {} \;

# The index the library would otherwise build on every launch by opening every
# plugin. Made after the rpath change, since it remembers each file's size.
"$LIB/vlc/vlc-cache-gen" "$OUT/plugins"

# The licences of what travels inside, which have to travel with it.
mkdir -p "$OUT/licences"
for so in "$OUT"/*.so*; do
    [ -L "$so" ] && continue
    pkg=$(dpkg -S "$(basename "$so")" 2>/dev/null | head -1 | cut -d: -f1) || true
    [ -n "$pkg" ] && [ -f "/usr/share/doc/$pkg/copyright" ] \
        && cp "/usr/share/doc/$pkg/copyright" "$OUT/licences/$pkg.txt"
done
for pkg in libvlc5 libvlccore9 vlc-plugin-base; do
    cp "/usr/share/doc/$pkg/copyright" "$OUT/licences/$pkg.txt" 2>/dev/null || true
done

if [ -n "$OWNER" ]; then chown -R "$OWNER" "$OUT"; fi

echo "audio folder: $(du -sh "$OUT" | cut -f1), $(find "$OUT" -name '*.so*' | wc -l) libraries and plugins"

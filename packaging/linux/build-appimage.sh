#!/bin/bash
# Blazify Project (C) 2026
# Licensed under GPL-3.0
#
# Builds Blazify.AppImage: the application, plus the audio library and its
# decoders, in one file that plays on a machine where nothing was installed.
#
#   ./gradlew :app:createDistributable
#   packaging/linux/build-appimage.sh [app folder] [output file]
#
# Needs docker or podman: the audio library is gathered inside a Debian 12
# container, so what goes in loads on older distributions as well as newer
# ones, whatever this machine happens to run. The gathered folder is kept in
# ~/.cache/blazify-build and reused until collect-audio.sh changes.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
APP=${1:-$ROOT/app/build/compose/binaries/main/app/Blazify}
OUT=${2:-$ROOT/app/build/compose/binaries/main/appimage/Blazify.AppImage}
WORK=$ROOT/app/build/appimage
CACHE=${XDG_CACHE_HOME:-$HOME/.cache}/blazify-build

if [ ! -x "$APP/bin/Blazify" ]; then
    echo "No application at $APP — run ./gradlew :app:createDistributable first" >&2
    exit 1
fi
mkdir -p "$CACHE"

# The audio folder, gathered once per version of the script that gathers it.
key=$(sha256sum "$HERE/collect-audio.sh" | cut -c1-16)
AUDIO=$CACHE/audio-$key
if [ ! -f "$AUDIO/libvlc.so.5" ]; then
    mkdir -p "$AUDIO"
    if docker info >/dev/null 2>&1; then
        # Docker writes as root, so the files are handed back afterwards.
        docker run --rm -v "$HERE:/scripts:ro" -v "$AUDIO:/out" debian:12 \
            bash /scripts/collect-audio.sh /out "$(id -u):$(id -g)"
    elif command -v podman >/dev/null; then
        # Rootless podman's root already is the person running it.
        podman run --rm -v "$HERE:/scripts:ro,Z" -v "$AUDIO:/out:Z" docker.io/library/debian:12 \
            bash /scripts/collect-audio.sh /out
    else
        echo "Needs docker or podman to gather the audio library" >&2
        exit 1
    fi
fi

TOOL=${APPIMAGETOOL:-$CACHE/appimagetool}
if [ ! -x "$TOOL" ]; then
    curl -fsSL -o "$TOOL" \
        https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-x86_64.AppImage
    chmod +x "$TOOL"
fi

DIR=$WORK/AppDir
rm -rf "$WORK"
mkdir -p "$DIR/lib"
cp -a "$APP/." "$DIR/"
cp -a "$AUDIO" "$DIR/lib/audio"
cp "$ROOT/packaging/blazify.png" "$DIR/blazify.png"
ln -s blazify.png "$DIR/.DirIcon"

# Only says where the audio folder is. The application decides whether to use
# it, and nothing here goes into a search path for the whole program, which
# every browser or helper it starts would inherit.
cat > "$DIR/AppRun" <<'EOF'
#!/bin/sh
HERE="$(dirname "$(readlink -f "$0")")"
export BLAZIFY_AUDIO_DIR="$HERE/lib/audio"
exec "$HERE/bin/Blazify" "$@"
EOF
chmod +x "$DIR/AppRun"

cat > "$DIR/blazify.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=Blazify
Comment=A music player
Exec=Blazify
Icon=blazify
Categories=Audio;AudioVideo;Player;
Terminal=false
StartupWMClass=com-blazify-desktop-MainKt
EOF

mkdir -p "$(dirname "$OUT")"
# Unpacked and run rather than mounted, so it works where FUSE doesn't.
APPIMAGE_EXTRACT_AND_RUN=1 ARCH=x86_64 "$TOOL" --no-appstream "$DIR" "$OUT" >/dev/null
echo "$OUT ($(du -h "$OUT" | cut -f1))"

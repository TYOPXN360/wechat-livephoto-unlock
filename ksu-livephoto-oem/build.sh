#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BUILD_DIR="$SCRIPT_DIR/build"
DIST_DIR="$SCRIPT_DIR/dist"
OEM_JAR="${LIVEPHOTO_LITE_JAR:-$SCRIPT_DIR/vendor/livephoto-lite.jar}"

die() {
    printf 'error: %s\n' "$*" >&2
    exit 1
}

if [ -n "${JAVA_HOME:-}" ]; then
    PATH="$JAVA_HOME/bin:$PATH"
    export PATH
fi
for tool in javac java zip unzip; do
    command -v "$tool" >/dev/null 2>&1 || die "missing required tool: $tool"
done

[ -f "$OEM_JAR" ] || die "missing OEM engine: $OEM_JAR (set LIVEPHOTO_LITE_JAR if needed)"

if [ -z "${ANDROID_JAR:-}" ] || [ -z "${D8:-}" ]; then
    SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    [ -n "$SDK_ROOT" ] || die "set ANDROID_HOME (or ANDROID_SDK_ROOT), or set ANDROID_JAR and D8 directly"
    if [ -z "${ANDROID_JAR:-}" ]; then
        ANDROID_JAR="$(find "$SDK_ROOT/platforms" -maxdepth 2 -name android.jar -type f 2>/dev/null | sort -V | tail -n 1 || true)"
    fi
    if [ -z "${D8:-}" ]; then
        D8="$(find "$SDK_ROOT/build-tools" -maxdepth 2 -type f -name d8 2>/dev/null | sort -V | tail -n 1 || true)"
    fi
fi
[ -f "$ANDROID_JAR" ] || die "android.jar not found; set ANDROID_JAR explicitly"
[ -x "$D8" ] || die "d8 not found; set D8 explicitly"

VERSION="$(sed -n 's/^version=//p' "$SCRIPT_DIR/module.prop" | head -n 1)"
[ -n "$VERSION" ] || die "could not read version from module.prop"

# Companion libxposed module. It is installed by customize.sh on devices
# outside the WeChat 8.0.82 manufacturer whitelist.
LSP_APK="${LIVEPHOTO_LSP_APK:-}"
if [ -z "$LSP_APK" ]; then
    for candidate in \
        "$REPO_ROOT"/livephoto-cloud/build/outputs/apk/release/*.apk \
        "$REPO_ROOT"/livephoto-cloud/build/outputs/apk/debug/*.apk; do
        if [ -f "$candidate" ]; then
            LSP_APK="$candidate"
            break
        fi
    done
fi
if [ -z "$LSP_APK" ] || [ ! -f "$LSP_APK" ]; then
    die "missing companion LSP APK; run $REPO_ROOT/gradlew :livephoto-cloud:assembleDebug or set LIVEPHOTO_LSP_APK=/path/to/apk"
fi
unzip -tqq "$LSP_APK" >/dev/null 2>&1 || die "invalid companion APK: $LSP_APK"
unzip -p "$LSP_APK" META-INF/xposed/java_init.list 2>/dev/null | grep -qx "com.ty.livephotocloudunlock.LivePhotoCloudHook" || die "companion APK has unexpected libxposed metadata: $LSP_APK"

rm -rf -- "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes-wrapper" "$BUILD_DIR/classes-stubs" \
         "$BUILD_DIR/wrapper-dex" "$BUILD_DIR/stub-dex" "$BUILD_DIR/engine"

echo '==> compiling boot-classpath wrapper'
javac -encoding UTF-8 --release 17 -classpath "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes-wrapper" \
    "$SCRIPT_DIR/src/com/motion/core/LivePhotoCore.java"

echo '==> compiling MiSight stubs'
javac -encoding UTF-8 --release 17 -classpath "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes-stubs" \
    "$SCRIPT_DIR/src/com/miui/misight/MiEvent.java" \
    "$SCRIPT_DIR/src/com/miui/misight/MiSight.java"

mapfile -t WRAPPER_CLASSES < <(find "$BUILD_DIR/classes-wrapper" -type f -name '*.class' | sort)
mapfile -t STUB_CLASSES < <(find "$BUILD_DIR/classes-stubs" -type f -name '*.class' | sort)
[ "${#WRAPPER_CLASSES[@]}" -gt 0 ] || die 'no wrapper classes compiled'
[ "${#STUB_CLASSES[@]}" -gt 0 ] || die 'no stub classes compiled'

"$D8" --min-api 31 --lib "$ANDROID_JAR" --output "$BUILD_DIR/wrapper-dex" "${WRAPPER_CLASSES[@]}"
"$D8" --min-api 31 --lib "$ANDROID_JAR" --output "$BUILD_DIR/stub-dex" "${STUB_CLASSES[@]}"

WRAPPER_JAR="$BUILD_DIR/livephoto-oem.jar"
( cd "$BUILD_DIR/wrapper-dex" && zip -q -0 -X "$WRAPPER_JAR" classes.dex )
[ "$(unzip -Z1 "$WRAPPER_JAR")" = "classes.dex" ] || die 'unexpected wrapper jar layout'

echo '==> building OEM engine jar with MiSight stubs'
unzip -q "$OEM_JAR" -d "$BUILD_DIR/engine"
[ -f "$BUILD_DIR/engine/classes.dex" ] || die 'OEM engine jar has no classes.dex'
[ ! -e "$BUILD_DIR/engine/classes2.dex" ] || die 'OEM engine jar already has classes2.dex'
cp "$BUILD_DIR/stub-dex/classes.dex" "$BUILD_DIR/engine/classes2.dex"

ENGINE_JAR="$BUILD_DIR/livephoto-lite.jar"
mapfile -t ENGINE_ENTRIES < <(cd "$BUILD_DIR/engine" && find . -type f -printf '%P\n' | sort)
( cd "$BUILD_DIR/engine" && zip -q -0 -X "$ENGINE_JAR" "${ENGINE_ENTRIES[@]}" )

echo '==> assembling KernelSU module'
MODULE_DIR="$BUILD_DIR/module"
mkdir -p "$MODULE_DIR/system/framework"
cp "$SCRIPT_DIR/module.prop" "$MODULE_DIR/module.prop"
for script in post-fs-data.sh post-mount.sh boot-completed.sh; do
    cp "$SCRIPT_DIR/$script" "$MODULE_DIR/$script"
    chmod 0755 "$MODULE_DIR/$script"
done
cp "$SCRIPT_DIR/livephoto-oem-common.sh" "$MODULE_DIR/livephoto-oem-common.sh"
cp -R "$SCRIPT_DIR/initrc" "$MODULE_DIR/initrc"
cp "$SCRIPT_DIR/LICENSE" "$MODULE_DIR/LICENSE"
cp "$SCRIPT_DIR/THIRD_PARTY_NOTICES.md" "$MODULE_DIR/THIRD_PARTY_NOTICES.md"
cp "$SCRIPT_DIR/README.md" "$MODULE_DIR/README.md"
cp "$SCRIPT_DIR/customize.sh" "$MODULE_DIR/customize.sh"
chmod 0755 "$MODULE_DIR/customize.sh"
mkdir -p "$MODULE_DIR/tools"
cp "$LSP_APK" "$MODULE_DIR/tools/livephoto-cloud.apk"
chmod 0644 "$MODULE_DIR/tools/livephoto-cloud.apk"
cp "$REPO_ROOT/LICENSE" "$MODULE_DIR/tools/LivePhotoCloud-LICENSE.txt"
cp "$REPO_ROOT/livephoto-cloud/README.md" "$MODULE_DIR/tools/LivePhotoCloud-README.md"
cp "$WRAPPER_JAR" "$MODULE_DIR/system/framework/livephoto-oem.jar"
cp "$ENGINE_JAR" "$MODULE_DIR/system/framework/livephoto-lite.jar"

mkdir -p "$DIST_DIR"
OUT="$DIST_DIR/wechat-livephoto-oem-$VERSION.zip"
rm -f -- "$OUT"
( cd "$MODULE_DIR" && zip -q -r -X "$OUT" module.prop \
    post-fs-data.sh post-mount.sh boot-completed.sh livephoto-oem-common.sh \
    initrc system LICENSE THIRD_PARTY_NOTICES.md README.md customize.sh tools )
unzip -tqq "$OUT"

echo
echo "Module:  $OUT"
echo "Wrapper: $WRAPPER_JAR"
echo "Engine:  $ENGINE_JAR"
echo "Companion: $LSP_APK"
echo
unzip -l "$OUT"
if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$OUT"
fi

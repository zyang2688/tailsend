#!/bin/bash
# 编 Mac 版 TailSend：Go 核心 → libtailsend.a，Swift → TailSend.app（不需要 Xcode）。
# 用法：./build.sh            编出 build/TailSend.app
#       ./build.sh install    再装到 ~/Applications 并打开
set -euo pipefail
cd "$(dirname "$0")"
ROOT=$(cd .. && pwd)
mkdir -p build

# Go 核心（有改动才重编）
if [ ! -f build/libtailsend.a ] || [ -n "$(find "$ROOT/core" -name '*.go' -newer build/libtailsend.a | head -1)" ]; then
  echo "== Go 核心"
  ( cd "$ROOT/core" && { [ -f "$ROOT/env.sh" ] && source "$ROOT/env.sh" >/dev/null || true; } && \
    GOFLAGS="${TAILSEND_GOFLAGS:-}" GOPROXY="${TAILSEND_GOPROXY:-$(go env GOPROXY)}" CGO_ENABLED=1 MACOSX_DEPLOYMENT_TARGET=13.0 \
    go build -buildmode=c-archive -trimpath -ldflags="-s -w" -o "$ROOT/mac/build/libtailsend.a" ./macbridge )
fi

echo "== Swift"
APP=build/TailSend.app
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
swiftc -O -swift-version 5 -target arm64-apple-macos13.0 \
  -import-objc-header Sources/bridge.h \
  Sources/*.swift build/libtailsend.a \
  -framework AppKit -framework UniformTypeIdentifiers -framework Security -framework SystemConfiguration \
  -lresolv \
  -o "$APP/Contents/MacOS/TailSend"
cp Info.plist "$APP/Contents/Info.plist"
[ -f build/AppIcon.icns ] && cp build/AppIcon.icns "$APP/Contents/Resources/"

# 系统“共享”菜单的扩展（必须在沙盒里，先签它再签外面的 App）
EXT="$APP/Contents/PlugIns/TailSendShare.appex"
mkdir -p "$EXT/Contents/MacOS" "$EXT/Contents/Resources"
swiftc -O -swift-version 5 -target arm64-apple-macos13.0 -module-name TailSendShare \
  -parse-as-library -application-extension Share/*.swift \
  -framework AppKit -framework UniformTypeIdentifiers -Xlinker -e -Xlinker _NSExtensionMain \
  -o "$EXT/Contents/MacOS/TailSendShare"
cp Share/Info.plist "$EXT/Contents/Info.plist"
[ -f build/AppIcon.icns ] && cp build/AppIcon.icns "$EXT/Contents/Resources/"
codesign --force --sign - --identifier io.github.zyang2688.tailsend.mac.share --entitlements Share/Share.entitlements "$EXT"

codesign --force --sign - --identifier io.github.zyang2688.tailsend.mac "$APP"
echo "== 好了：$APP"

if [ "${1:-}" = "install" ]; then
  mkdir -p ~/Applications
  pkill -x TailSend 2>/dev/null && sleep 1 || true
  rm -rf ~/Applications/TailSend.app
  cp -R "$APP" ~/Applications/
  # 登记“共享”菜单的扩展并打开；build/ 里那份不登记，免得系统认错
  pluginkit -r "$ROOT/mac/build/TailSend.app/Contents/PlugIns/TailSendShare.appex" 2>/dev/null || true
  pluginkit -a ~/Applications/TailSend.app/Contents/PlugIns/TailSendShare.appex || true
  pluginkit -e use -i io.github.zyang2688.tailsend.mac.share || true
  open ~/Applications/TailSend.app
  echo "== 已装到 ~/Applications/TailSend.app 并打开"
fi

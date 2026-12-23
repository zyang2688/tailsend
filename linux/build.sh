#!/bin/bash
# 编 Linux 版 TailSend：Go 核心 → libtailsend.so，界面是 Python（GTK4），不用编。
# 用法：./build.sh            编出 build/libtailsend.so，然后可以直接 ./build.sh run
#       ./build.sh run        在仓库里直接跑
#       ./build.sh install    装到 ~/.local（PREFIX=/usr DESTDIR=… 可以改，打包用）
#       ./build.sh uninstall  删掉装的文件（设置和收到的东西不动）
set -euo pipefail
cd "$(dirname "$0")"
ROOT=$(cd .. && pwd)
[ -f "$ROOT/env.sh" ] && source "$ROOT/env.sh"
PREFIX=${PREFIX:-$HOME/.local}
DEST=${DESTDIR:-}$PREFIX
ID=io.github.zyang2688.tailsend
ICON=icons/hicolor/scalable/apps/$ID.svg

if [ "${1:-}" = uninstall ]; then
  rm -rf "$DEST/lib/tailsend"
  rm -f "$DEST/bin/tailsend" "$DEST/share/applications/$ID.desktop" "$DEST/share/$ICON"
  echo "== 已删除"
  exit
fi

# Go 核心（有改动才重编）
if [ ! -f build/libtailsend.so ] || [ -n "$(find "$ROOT/core" -name '*.go' -newer build/libtailsend.so | head -1)" ]; then
  command -v go >/dev/null || { echo "找不到 go" >&2; exit 1; }
  echo "== Go 核心"
  mkdir -p build
  (cd "$ROOT/core" && CGO_ENABLED=1 go build -buildmode=c-shared -trimpath -ldflags="-s -w" -o "$ROOT/linux/build/libtailsend.so" ./macbridge)
fi
echo "== 好了：build/libtailsend.so"

case "${1:-}" in
run)
  exec /usr/bin/python3 src/main.py "${@:2}"
  ;;
install)
  install -Dm755 build/libtailsend.so "$DEST/lib/tailsend/libtailsend.so"
  install -m644 src/*.py "$DEST/lib/tailsend/"
  install -Dm644 "data/$ID.desktop" "$DEST/share/applications/$ID.desktop"
  # 桌面环境的 PATH 里不一定有 ~/.local/bin，写全路径
  sed -i "s|^Exec=.*|Exec=$PREFIX/bin/tailsend|" "$DEST/share/applications/$ID.desktop"
  install -Dm644 "data/$ICON" "$DEST/share/$ICON"
  mkdir -p "$DEST/bin"
  cat >"$DEST/bin/tailsend" <<EOF
#!/bin/sh
export TAILSEND_COMMAND="$PREFIX/bin/tailsend"
exec /usr/bin/python3 "$PREFIX/lib/tailsend/main.py" "\$@"
EOF
  chmod 755 "$DEST/bin/tailsend"
  echo "== 已装到 $DEST，运行 tailsend 或从应用列表打开"
  ;;
esac

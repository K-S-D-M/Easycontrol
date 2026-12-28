#!/usr/bin/env bash
# 构建热更新模块 dex：javac 编译模块源码，d8 转 dex。
# 需要 JDK 与 Android SDK build-tools（d8）；接口类取自应用源码。
# 产物：hotfix/module.dex（示例模块）、hotfix/module-empty.dex（空模块，
# 用于验证动态控件消失）。模块如需直接调用 Android API，设置
# ANDROID_HOME 后脚本会自动把 android.jar 加入编译类路径。
set -euo pipefail
cd "$(dirname "$0")/.."
D8="${D8:-d8}"
INTERFACE_DIR=easycontrol/app/src/main/java/top/saymzx/easycontrol/app/hotfix
CLASSPATH_ARGS=()
if [ -n "${ANDROID_HOME:-}" ]; then
  ANDROID_JAR=$(find "$ANDROID_HOME/platforms" -name android.jar 2>/dev/null | sort | tail -1)
  [ -n "$ANDROID_JAR" ] && CLASSPATH_ARGS=(-cp "$ANDROID_JAR")
fi

build_module() {
  local src_dir="$1" out_dex="$2" name="$3"
  local out="hotfix/build/$name"
  rm -rf "$out"
  mkdir -p "$out/classes" "$out/dex"
  javac "${CLASSPATH_ARGS[@]}" -d "$out/classes" \
    "$INTERFACE_DIR/HotModule.java" \
    "$INTERFACE_DIR/HotMount.java" \
    "$INTERFACE_DIR/HotHost.java" \
    "$INTERFACE_DIR/HotUiItem.java" \
    "$src_dir/top/saymzx/easycontrol/hotfix/ModuleImpl.java"
  # 仅打包模块自身类；接口类由底包类加载器提供
  "$D8" --output "$out/dex" "$out/classes/top/saymzx/easycontrol/hotfix/"*.class
  cp "$out/dex/classes.dex" "$out_dex"
  echo "已生成 $out_dex"
}

build_module hotfix/module/src hotfix/module.dex module
build_module hotfix/module-empty/src hotfix/module-empty.dex module-empty

# 生成热更新清单 module.json：应用内检查更新时比对标记并校验 SHA-256
MARKER=$(grep -o 'return "[^"]*";' hotfix/module/src/top/saymzx/easycontrol/hotfix/ModuleImpl.java | head -1 | sed 's/return "//;s/";//')
API_VERSION=$(grep -A1 'public int apiVersion' hotfix/module/src/top/saymzx/easycontrol/hotfix/ModuleImpl.java | grep -o '[0-9]\+' | head -1)
SHA256=$(sha256sum hotfix/module.dex | cut -d' ' -f1)
SIZE=$(stat -c%s hotfix/module.dex)
cat > hotfix/module.json <<EOF
{"marker":"$MARKER","apiVersion":${API_VERSION:-1},"sha256":"$SHA256","size":$SIZE}
EOF
echo "已生成 hotfix/module.json（标记 $MARKER）"

#!/usr/bin/env bash
# 构建热更新模块 dex：javac 编译模块源码，d8 转 dex。
# 需要 JDK 与 Android SDK build-tools（d8）；接口类取自应用源码。
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=hotfix/build
mkdir -p "$OUT/classes"
javac -d "$OUT/classes" \
  easycontrol/app/src/main/java/top/saymzx/easycontrol/app/hotfix/HotModule.java \
  hotfix/module/src/top/saymzx/easycontrol/hotfix/ModuleImpl.java
D8="${D8:-d8}"
mkdir -p "$OUT/dex"
"$D8" --output "$OUT/dex" "$OUT/classes/top/saymzx/easycontrol/hotfix/ModuleImpl.class"
cp "$OUT/dex/classes.dex" hotfix/module.dex
echo "已生成 hotfix/module.dex"

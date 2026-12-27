#!/usr/bin/env bash
# 开发期热更新推送：把模块 dex 推到测试包应用目录并重启进程，不重装。
# 用法：scripts/hot-push.sh [adb-serial] [module.dex 路径]
# 仅测试包（.debug）启用热更新通道；正式版不带此通道。
set -euo pipefail
SERIAL="${1:-}"
DEX="${2:-hotfix/module.dex}"
PKG="top.saymzx.easycontrol.app.debug"
ADB="${ADB:-adb}"
ARGS=()
[ -n "$SERIAL" ] && ARGS=(-s "$SERIAL")
"$ADB" "${ARGS[@]}" shell mkdir -p "/sdcard/Android/data/$PKG/files/hotfix"
"$ADB" "${ARGS[@]}" push "$DEX" "/sdcard/Android/data/$PKG/files/hotfix/module.dex"
"$ADB" "${ARGS[@]}" shell am force-stop "$PKG"
"$ADB" "${ARGS[@]}" shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null
echo "已推送并重启，查看 Download/easycontrol.log 中 hotfix 标记确认生效"

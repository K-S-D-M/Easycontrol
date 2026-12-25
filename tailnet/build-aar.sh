#!/usr/bin/env bash
# 生成内嵌组网桥接 AAR（gomobile bind）。
# 前置：Go、gomobile、Android SDK 与 NDK；环境变量 ANDROID_HOME、ANDROID_NDK_HOME。
set -euo pipefail
cd "$(dirname "$0")"
export GOFLAGS="${GOFLAGS:--mod=mod}"
mkdir -p ../easycontrol/app/libs
gomobile bind \
  -target=android/arm64,android/arm \
  -androidapi 26 \
  -javapkg=top.saymzx.easycontrol.tailnet \
  -o ../easycontrol/app/libs/tailnet.aar \
  ./bridge
ls -lh ../easycontrol/app/libs/tailnet.aar

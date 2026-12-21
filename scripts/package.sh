#!/bin/bash
# 把 xcodebuild 的产物打包成两种 ipa，并做 ad-hoc 签名（保留 HealthKit entitlements，
# 之后由 Sideloadly / Xcode 用你的 Apple ID 重签时才能带上权限）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

WATCH_APP="build/Build/Products/Release-watchos/WatchBridge.app"
IOS_APP="build/Build/Products/Release-iphoneos/WatchBridge.app"
PLISTBUDDY="/usr/libexec/PlistBuddy"

echo "== 产物检查 =="
test -d "$WATCH_APP" || { echo "缺少手表 App: $WATCH_APP"; exit 1; }
test -d "$IOS_APP" || { echo "缺少 iOS 容器 App: $IOS_APP"; exit 1; }

rm -rf dist
mkdir -p dist/standalone/Payload dist/companion/Payload

sign_app() {
  # $1 = .app 路径, $2 = entitlements
  codesign --force --sign - --timestamp=none --generate-entitlement-der --entitlements "$2" "$1"
  echo "-- 签名信息: $1"
  codesign -dv --entitlements :- "$1" 2>&1 | grep -E "Identifier|healthkit|Signature" || true
}

echo "== 1/2 独立手表版 ipa =="
cp -R "$WATCH_APP" dist/standalone/Payload/WatchBridge.app
SP=dist/standalone/Payload/WatchBridge.app/Info.plist
$PLISTBUDDY -c "Add :WKWatchOnly bool true" "$SP"
$PLISTBUDDY -c "Delete :WKCompanionAppBundleIdentifier" "$SP"
sign_app dist/standalone/Payload/WatchBridge.app watch/Watch/WatchBridge.entitlements
(cd dist/standalone && zip -qry "$ROOT/dist/WatchBridge-watchOS-standalone.ipa" Payload)

echo "== 2/2 iOS 容器版 ipa（推荐：iPhone 装上后手表自动可装） =="
cp -R "$IOS_APP" dist/companion/Payload/WatchBridge.app
mkdir -p dist/companion/Payload/WatchBridge.app/Watch
cp -R "$WATCH_APP" dist/companion/Payload/WatchBridge.app/Watch/WatchBridge.app
sign_app dist/companion/Payload/WatchBridge.app/Watch/WatchBridge.app watch/Watch/WatchBridge.entitlements
sign_app dist/companion/Payload/WatchBridge.app watch/iOS/Container.entitlements
(cd dist/companion && zip -qry "$ROOT/dist/WatchBridge-iOS-companion.ipa" Payload)

echo "== 完成 =="
ls -la dist/*.ipa

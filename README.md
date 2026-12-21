# WatchBridge — 自建「安卓 ↔ Apple Watch」桥梁

不再依赖 vivo 的私有协议。思路是自己写一个 watchOS App：

```
Apple Watch ──BLE(自定义服务)──► Android 手机
 WatchBridge.app                 WatchBridge.apk
 HealthKit 读取心率/步数/能量      扫描 → 连接 → 订阅 → 显示
 作为 BLE 外设广播                作为 BLE 中心连接
```

- 手表端全部使用公开 API（HealthKit + CoreBluetooth），不存在加密黑盒。
- 传输内容是一条条小于 MTU 的 JSON 消息，例如 `{"t":"hr","v":72}`、`{"t":"sum","steps":5231,"kcal":312,"m":3200}`。
- 手机端已在本机构建并通过签名：`dist/WatchBridge-android.apk`。
- 手表端需要 GitHub Actions 的 macOS 环境编译，见下文。

---

## 一、编译手表端（GitHub Actions）

本机没有 Mac，所以用 Actions 编译。只需做一次：

```bash
cd WatchBridge
git remote add origin https://github.com/<你的GitHub用户名>/WatchBridge.git
git push -u origin main
```

（请先在 GitHub 网页上新建一个**空仓库**，名字 `WatchBridge`，不要勾选 README / .gitignore。）

推送后 Actions 会自动运行，也可在仓库页面 → **Actions** → **Build WatchBridge (watchOS)** → **Run workflow** 手动触发。
大约 5～10 分钟后，在该次运行的页面底部 **Artifacts** 里下载 `WatchBridge-ipa`，解压得到：

| 文件 | 用途 |
|---|---|
| `WatchBridge-iOS-companion.ipa` | **推荐**。装到 iPhone，再由 iPhone 把手表端装到手表上 |
| `WatchBridge-watchOS-standalone.ipa` | 独立手表版，给支持直接安装 watchOS App 的工具用 |

## 二、安装到 Apple Watch

**方案 A（推荐）：Sideloadly + iOS 容器版**

1. 在电脑安装 Sideloadly（sideloadly.io），用数据线连接 iPhone。
2. 拖入 `WatchBridge-iOS-companion.ipa`，填入你的 Apple ID（免费账号即可），点 Start。
   首次需要在 iPhone 上信任开发者：设置 → 通用 → VPN与设备管理。
3. 打开 iPhone 上的 **Watch** App → 滑到底部「可用 App」→ 点 **WatchBridge** → 安装。
4. 在手表上打开 WatchBridge，依次允许「健康」和「蓝牙」权限，点 **开始**。
   屏幕上会显示本机名称（形如 `WB-1A2B`）和「等待连接」。

**方案 B：Xcode（需要一台 Mac，最稳）**

克隆本仓库后执行 `cd watch && xcodegen generate`，打开 `WatchBridge.xcodeproj`，
选中 WatchBridge target，在 Signing & Capabilities 里选自己的 Team，连上手表直接 Run。

> 注意：免费 Apple ID 签名的 App 每 7 天需要重新签名一次。

## 三、安装安卓端并连接

1. 把 `dist/WatchBridge-android.apk` 传到手机安装。
2. 打开 App，授予全部权限（位置、附近的设备、通知）。
3. 确保 **蓝牙** 和 **位置信息（GPS 开关）** 都处于打开状态（Android 扫描 BLE 的系统要求，不是 App 要定位）。
4. 手表端保持「运行中」，手机端会自动扫描 → 连接 → 显示心率、步数、能量、距离。

连接逻辑全部自动：扫描、连接、MTU 协商、订阅、断线重连、心跳保活都由 App 完成，
界面只有「连接/重连」「断开」「立即同步」和一个向手表发送文字的输入框。

## 四、工作原理与保活

- 手表端点「开始」后会开一个 `other` 类型的锻炼会话，目的只是让 watchOS 不把 App 挂起、并持续产生心率样本；不会保存任何锻炼记录。
- 手表端每隔 30 秒推送一次今日汇总；每产生一条新心率样本就推送一次心率。
- 手机端每 10 秒 ping 一次，每分钟主动拉一次汇总；35 秒收不到任何数据则自动重连。
- 关闭手表端 App 或点「停止」即结束会话并停止广播。

## 五、排错

| 现象 | 处理 |
|---|---|
| 手机一直「正在扫描手表」 | 手表端是否已点「开始」且蓝牙为「已开启」；手机位置信息开关是否打开 |
| 连接后马上断开 | 看日志里的 status 值；手表端是否在后台被挂起（保持「开始」状态即可） |
| 手表端闪退 | 多半是签名时丢了 HealthKit 权限；用方案 B（Xcode）重装 |
| Actions 编译失败 | 打开失败的那一步，把最后 30 行日志发给我 |
| 手表上找不到 WatchBridge | 确认 iPhone 和手表系统版本 ≥ watchOS 9；在 Watch App 里下拉刷新「可用App」 |

## 六、目录结构

```
WatchBridge/
├─ .github/workflows/build-watch.yml   Actions 工作流
├─ scripts/package.sh                  打包 + ad-hoc 签名两种 ipa
├─ watch/
│  ├─ project.yml                      XcodeGen 工程定义
│  ├─ Watch/                           watchOS App（Swift）
│  │  ├─ WBApp.swift                   入口
│  │  ├─ ContentView.swift             界面
│  │  ├─ BridgeModel.swift             状态与消息逻辑
│  │  ├─ BlePeripheral.swift           CoreBluetooth 外设
│  │  ├─ HealthStore.swift             HealthKit 读取 + 保活会话
│  │  ├─ Info.plist / WatchBridge.entitlements
│  └─ iOS/                             iOS 容器 App（仅用于安装）
└─ android/
   ├─ build.sh                         本地构建脚本
   └─ app/                             安卓端源码（Java，无第三方依赖）
```

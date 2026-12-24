# WatchBridge — 自建「安卓 ↔ Apple Watch」桥梁

不再依赖 vivo 的私有协议。思路是自己写一个 watchOS App：

```
Apple Watch ──BLE(自定义服务)──► Android 手机
 WatchBridge.app                 WatchBridge.apk
 HealthKit 读取心率/步数/能量      广播 GATT 服务 → 下发数据
 作为 BLE 中心(central)连接        作为 BLE 外设(GATT Server)
```

> 方向说明：watchOS 不支持 `CBPeripheralManager` 广播服务（外设角色不可用），
> 所以只能由手表（central）扫描并连接手机（GATT Server）。这与 vivo 方案的方向一致。

- 手表端全部使用公开 API（HealthKit + CoreBluetooth），不存在加密黑盒。
- 传输内容是 JSON 消息，短消息直接发，长消息按协商后的单帧上限自动分片（帧格式 `~<id>:<序号>/<总数>:<数据>`），两端均可重组。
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

> 若构建在排队约 15 分钟后失败、日志里一个步骤都没有：这是 GitHub 托管 macOS runner 容量不足（2026 年 12 月起的已知情况，不是代码错误）。
> 仓库内的 `retry-unstarted.yml` 会自动重跑这类未分到机器的作业（最多 8 次，每次约 16 分钟）；`build-watch.yml` 还设置了每 4 小时一次的定时重试。也可以稍后在 Actions 页面点 **Re-run all jobs**。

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
   点 **开始** 后手表会自动扫描安卓手机的广播，界面显示「等待连接」/「已连接」。

**方案 B：Xcode（需要一台 Mac，最稳）**

克隆本仓库后执行 `cd watch && xcodegen generate`，打开 `WatchBridge.xcodeproj`，
选中 WatchBridge target，在 Signing & Capabilities 里选自己的 Team，连上手表直接 Run。

> 注意：免费 Apple ID 签名的 App 每 7 天需要重新签名一次。

## 三、安装安卓端并连接

1. 把 `dist/WatchBridge-android.apk` 传到手机安装。
2. 打开 App，授予全部权限（位置、附近的设备、通知）。
3. 确保 **蓝牙** 打开（部分机型广播还要求打开 **位置信息/GPS 开关**；安卓端作为外设需要手机支持 BLE 广播，绝大多数 2016 年后的手机都支持）。
4. 手机端会显示「等待手表连接」并持续广播；手表端保持「运行中」，会自动扫描 → 连接 → 订阅 → 显示心率、步数、能量、距离。

连接逻辑全部自动：广播/扫描、连接、MTU 协商、订阅、断线重连、心跳保活都由 App 完成，
界面只有「连接/重连」「断开」「立即同步」和一个向手表发送文字的输入框。

## 三点五、v2 新增功能

**1. 历史健康数据回填（本地存储，不联网）**

- 连接后点「回填历史 7 天」，手表端会按天查询 HealthKit 并推送：每小时步数/活动能量/步行距离、每小时心率（均值/最低/最高）、血氧、腕部温度、呼吸频率、睡眠分期（卧床/未分类/清醒/核心/深睡/REM）、锻炼分钟与站立小时。
- 手机端把所有数据写入本机 SQLite（`watchbridge.db`），不上传任何地方。
- 心率、血氧、腕温、呼吸为稀疏样本；腕温与血氧需要戴表睡觉且开启相应功能才有数据。

**2. 健康报表**

- 点「查看报表」打开内置页面：概览卡片（日均步数、活动能量、睡眠、平均心率、血氧、腕温、呼吸）、每日步数柱状图、睡眠结构条、小时心率折线、血氧/腕温/呼吸趋势、每日明细表。
- 「导出 HTML」把报告存到 `Android/data/com.tom.watchbridge/files/reports/`，可随时用浏览器打开或发给别人。

**3. 通知转发到手表（微信、短信、QQ 等）**

- 在安卓端把「通知转发到手表」打开，并按提示在系统设置里给 WatchBridge 开启「通知使用权」。
- 之后微信等 App 的新通知（标题 + 正文）会经蓝牙实时发到手表，手表弹出系统通知并震动，界面里也保留最近 5 条。
- 只转发新消息，不转发常驻通知、下载进度、群组汇总；内容只走蓝牙，不联网、不落盘。
- 手表端收通知需要允许通知权限（点「开始」时会请求）。

**协议消息一览（v2）**

| 方向 | 消息 |
|---|---|
| 表→机 | `hello` `hr` `sum` `hist`(小时数组) `hrh`(小时心率) `spo2` `temp` `resp` `sleep`(片段) `ring` `hist_done` `pong` `ack` |
| 机→表 | `ping` `sync` `info` `msg` `hist`(days) `n`(app/title/text) |

## 四、工作原理与保活

- 保活有两条腿：`Info.plist` 里 `UIBackgroundModes = [bluetooth-central]`，与 vivo 手表端（`audio` + `bluetooth-central`）同一机制，watchOS 9+ 在 App 被挂起后仍保留与手机外设的连接；另外点「开始」后会开一个 `other` 类型的锻炼会话，让心率持续采样（不会保存任何锻炼记录）。
- 注意苹果对后台蓝牙的预算限制：后台扫描与及时提醒每天只有几次，超了会收到 `leGattNearBackgroundNotificationLimit` / `leGattExceededBackgroundNotificationLimit` 错误，因此这里靠"保持连接 + 心跳"而不是频繁重扫。
- 手表端每隔 30 秒推送一次今日汇总；每产生一条新心率样本就推送一次心率。
- 手机端每 10 秒 ping 一次，每分钟主动拉一次汇总；35 秒收不到任何数据则自动重连。
- 关闭手表端 App 或点「停止」即结束会话并停止扫描；手机端重新进入「等待手表连接」广播状态。

## 五、排错

| 现象 | 处理 |
|---|---|
| 手机一直「等待手表连接」 | 手表端是否已点「开始」且蓝牙为「已开启」；手机是否在广播（日志里应有「广播成功」）；部分机型需打开位置信息开关 |
| 手机日志「此手机不支持 BLE 外设广播」 | 该机型不具备 BLE 外设（GATT Server）能力，无法作为外设；需换手机 |
| 连接后马上断开 | 看日志里的 status 值；手表端是否在后台被挂起（保持「开始」状态即可） |
| 手表端闪退 | 多半是签名时丢了 HealthKit 权限；用方案 B（Xcode）重装 |
| Actions 编译失败 | 打开失败的那一步，把最后 30 行日志发给我 |
| 手表上找不到 WatchBridge | 确认 iPhone 和手表系统版本 ≥ watchOS 9；在 Watch App 里下拉刷新「可用App」 |
| 点「回填历史」后报表还是空的 | 先在手表端确认已允许 HealthKit 读取；回填过程见手机日志里的「入库: …」行 |
| 手表收不到微信通知 | 安卓端「通知转发到手表」是否为开、系统设置里是否给了 WatchBridge 通知使用权 |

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
│  │  ├─ BleCentral.swift              CoreBluetooth 中心：扫描/连接/分片/重组
│  │  ├─ HealthStore.swift             HealthKit 读取 + 保活会话 + 历史查询
│  │  ├─ HistorySync.swift             历史回填（按天按指标推送）
│  │  ├─ WatchNotifier.swift           手表本地通知 + 震动
│  │  ├─ Info.plist / WatchBridge.entitlements
│  └─ iOS/                             iOS 容器 App（仅用于安装）
└─ android/
   ├─ build.sh                         本地构建脚本
   └─ app/                             安卓端源码（Java，无第三方依赖）
      ├─ BleServer.java                GATT Server + 广播 + 分片
      ├─ BridgeService.java            前台服务
      ├─ MainActivity.java             主界面
      ├─ Db.java                       本地 SQLite
      ├─ Reports.java                  HTML 报表生成
      ├─ ReportActivity.java           报表页（WebView）
      └─ NotifListener.java            通知监听与转发
```

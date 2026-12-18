# 央视频电视直播 TV

把央视频网页直播页（`https://www.yangshipin.cn/tv/home`）封装成的 Android 电视 / 手机直播 App。
纯 WebView 壳 + 原生交互，内置 Node.js 聚合直播源服务，装上即看。

- **APK**：`YSP-TV-v1.6.0.apk`（已签名，约 135 MB）
- **包名**：`com.ysp.tv`　**版本**：1.6.0　**minSdk** 24（Android 7.0+）
- **双端**：电视（遥控器）与手机 / 平板（触屏）同一包可用
- **内置直播源**：iptv 聚合服务（akiralereal/iptv）随 App 本机运行，无需电脑 / NAS 常开

---

## 功能特性

- **内置 48 个央视频道**：央视 17 套（CCTV-1 ~ CCTV-17）+ 31 个省级卫视，纯网页播放，不依赖额外服务
- **内置聚合直播源**：akiralereal/iptv 服务随 App 本机运行（独立进程），提供上千个聚合频道
- **App 整包自更新**：启动自动检查 GitHub Release，有新版弹窗提示一键下载安装
- **EPG 节目单**：显示各台正在播的节目 + 「接下来」预告
- **频道搜索**：按台名 / 节目名实时筛选
- **收藏与分组**：收藏 / 央视 / 卫视 / 全部 / 直播源 五类页签
- **数字选台**：直接输频道号跳台
- **换台黑幕**：显示频道号 + 频道名 + 节目名，出画面即撤
- **开机自启动**：电视盒子重启后自动进入直播
- **管理后台 + 局域网订阅**：同网段设备可扫码 / 填订阅地址观看

---

## 使用方法

### 安装

1. **允许安装未知来源应用**（电视：`设置 → 安全与限制 → 未知来源`；手机按系统提示开启）
2. **把 APK 装到设备**，任选其一：
   - U 盘拷入电视，用文件管理器打开 APK 安装
   - 电视装「悟空遥控器 / 当贝市场」类工具，从电脑推送安装
   - 手机直接把 APK 传到手机安装（竖屏自动转横屏，音量键调系统音量）
   - 局域网命令（电视已开 ADB）：`adb connect <电视IP>:5555 && adb install -r YSP-TV-v1.6.0.apk`
3. 首次打开如弹出内核版本提示，点「仍然继续」即可

### 遥控器操作（电视）

| 按键 | 作用 |
|---|---|
| **OK** | 从屏幕左侧滑出频道列表（显示各台正在播的节目） |
| **长按 OK** | 收藏 / 取消收藏当前台 |
| **▲ / ▼** | 列表关闭时：直接换台（循环）；列表打开时：上下选择 |
| **◀ / ▶** | 列表打开时：切换分组页签（收藏 / 央视 / 卫视 / 全部 / 直播源） |
| **数字键 0-9** | 数字选台：连按输频道号，屏显 1.2 秒后自动跳台 |
| **返回** | 关列表；空白屏连按两次退出 |

长按 ▲▼ 连换台有节流，不会一路飞过去。

### 触屏操作（手机 / 平板）

| 手势 | 作用 |
|---|---|
| **上滑 / 下滑** | 换台（上滑下一个台，下滑上一个台） |
| **单击屏幕** | 开 / 关频道列表；播放失败时单击 = 重试 |
| **双击屏幕** | 收藏 / 取消收藏当前台 |
| **点频道行** | 直接换台；点右侧暗区关闭列表；点页签切换分组 |
| **返回键** | 关列表；连按两次退出 |

### 内置直播源服务

内置的 iptv 聚合服务默认关闭，需要时手动开启：

1. 频道列表 → 右滑到「直播源」页签 → 「直播源设置」
2. 点「开启内置直播源服务」
3. 首次启动需解压代码并抓取全量源（约 3~4 分钟），完成后「直播源」页签出现上千个频道

**改用局域网 / NAS 服务器**：如果本机无法运行内置服务（部分新机型），可在「直播源设置 → 修改直播源地址」填同一服务的外部地址，如 `http://192.168.31.10:1905`，效果一致。

**管理后台与订阅地址**：服务开启后，设置页会显示并支持一键复制
`http://<局域网IP>:1905/admin`（管理后台）和 `http://<局域网IP>:1905/interface.m3u`（订阅地址），
同一 WiFi 下的设备填订阅地址即可观看。

---

## 频道列表

- **央视 17 套**：CCTV-1 ~ CCTV-17
- **31 个省级卫视**：北京、天津、河北、山西、内蒙古、辽宁、吉林、黑龙江、东方（上海）、江苏、浙江、安徽、福建东南、江西、山东、河南、湖北、湖南、广东、广西、海南、重庆、四川、贵州、云南、西藏、陕西、甘肃、青海、宁夏、新疆

（按「31 个省级行政区各一套上星综合频道」口径，不含中国香港 / 中国澳门 / 中国台湾。）

---

## 已知限制

1. **App 是 WebView 壳**：央视频打不开，App 就打不开。页面改版不需要重编 App，但播放器清理 / 换台策略可能需要跟着调整。
2. **换台速度**取决于能否命中站点自带的频道项：命中时是站内软切换（快）；未命中则整页跳转，约 2~4 秒，期间由黑幕遮盖。
3. **VIP / 限免频道**（如 CCTV-3、CCTV-5+、CCTV-6、CCTV-8）央视频可能要求登录，这些台可能无法播放。
4. **需要设备能访问 `yangshipin.cn` 与 `csapi.yangshipin.cn`**：播放器要先从这个接口取服务器时间才能解析流地址，该域名不通时画面会长时间卡在缓冲。
5. **内置直播源的浏览器 / Python 模块不可用**：安卓设备没有 Chromium 和 python3，央视频扫码登录、会员台、投屏等功能缺失（其余模块不受影响）。
6. **H.265 频道**能否播放取决于设备芯片是否支持 HEVC 解码。

---

## 源码结构

```
android/app/src/main/
├── assets/inject.js                 注入脚本（纯 ES5，兼容老内核）
├── assets/player.html               外部直播源 hls.js 全屏播放页
├── assets/hls.min.js                hls.js v1.5.20
├── java/com/ysp/tv/
│   ├── MainActivity.java            WebView / UA 伪装 / 遥控器+手势 / 换台调度 / 数字选台
│   ├── Channel.java                 48 频道表 + 外部频道(m3u8)支持
│   ├── IptvSource.java              iptv 服务 M3U 拉取解析
│   ├── EpgManager.java              EPG 并发抓取 + protobuf 解析
│   ├── ChannelPanel.java            左侧滑出频道列表（页签 / 收藏星标 / 触屏点选）
│   ├── Favorites.java               收藏 + 上次频道（SharedPreferences）
│   ├── BootReceiver.java            开机自启动
│   ├── SwitchOverlay.java           换台黑幕遮罩（原生）
│   ├── AppUpdater.java              App 整包自更新
│   └── IptvNodeService.java         内置 Node 服务宿主（独立进程）
└── res/                             图标 / 主题 / 网络安全配置

iptv-server/                         akiralereal/iptv 完整源码（可独立在本机运行）
└── start-iptv.cmd                   本机启动脚本（1905 端口）
```

---

## 构建方式（如需改版重编）

```bash
export JAVA_HOME=<JDK21>
export ANDROID_HOME=<Android SDK>
cd android
./gradlew assembleRelease --no-daemon          # 产出 app-release-unsigned.apk

BT=$ANDROID_HOME/build-tools/36.0.0
$BT/zipalign.exe -f -p 4 app-release-unsigned.apk aligned.apk
$BT/apksigner.bat sign --ks ysp-release.jks --ks-pass pass:ysp2026tv \
  --ks-key-alias ysp --key-pass pass:ysp2026tv --out YSP-TV.apk aligned.apk
```

### 签名密钥（务必留存）

`android/ysp-release.jks`，别名 `ysp`，口令 `ysp2026tv`，有效期 10000 天。
**丢了就无法覆盖安装升级，只能卸载重装（会清掉本地数据）。**

---

## 自更新发布流程

App 通过 GitHub Release 实现整包自更新（仓库：`joelee7928/ysp-tv`）。发新版步骤：

1. 改代码后，把 `android/app/build.gradle` 里的 `versionCode` 和 `versionName` 升上去（如 `1.7.0`）
2. 重新打包 APK，命名保持 `YSP-TV-v1.7.0.apk` 格式
3. 在 GitHub 上新建 Release，tag 填 `v1.7.0`，上传新 APK
4. 老版本用户启动 App 时会自动检测到新版，提示下载安装

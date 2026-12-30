# kTV

[下载最新正式版](https://github.com/roy2651/kTV/releases/latest) · [版本说明](docs/release-notes.md) · [GitHub Actions](https://github.com/roy2651/kTV/actions/workflows/android.yml)

适合安卓投影仪、电视和电视盒子的原生直播播放器。遥控器选台，Media3 全屏播放。无需账号、浏览器或自建服务器。

**kTV 不附带直播频道或会员服务。** 添加自己有权使用的播放清单后即可选台。没有清单时，可以用内置的 8 秒测试片检查画面、运动流畅度和左右声道。

![首次启动和离线播放测试](docs/setup.png)

## 安装和使用

1. 在 [GitHub Releases](https://github.com/roy2651/kTV/releases/latest) 的 Assets 中下载签名版 APK，例如 `kTV-v1.0.0.apk`。通过 U 盘或设备文件管理器安装，要求 Android 6.0 及以上，且系统允许安装 APK。
2. 在首页输入订阅地址，或从系统文件选择器导入本机或 U 盘上的 UTF-8 文件。部分电视系统没有文件选择器，可使用地址导入。
3. 在「全部频道」用上下键选台，按确定播放。首次导入的清单中如有 CCTV-5，会优先选中该频道。后续启动优先选中上次从列表打开的频道。

> 正式版和 0.1.0 测试版可以同时安装。两者的数据独立，请在正式版重新导入订阅，确认可用后再决定是否保留测试版。

下面是使用**测试数据**生成的频道界面，图中频道不随 APK 提供。

![使用测试清单的频道界面](docs/channels.png)

| 位置 | 遥控器 | 操作 |
| --- | --- | --- |
| 频道列表 | 上下键、确定键 | 选台、全屏播放 |
| 频道列表 | 长按确定，或向右选择收藏 | 添加或取消收藏 |
| 首页 | 菜单键 | 管理订阅、立即刷新、播放测试片 |
| 播放中 | 上下键 | 在当前分组、收藏或全部频道中换台 |
| 播放中 | 左右键 | 手动切换同一频道的线路 |
| 播放中 | 确定键 | 暂停、继续或重试 |
| 播放中 | 菜单键、返回键 | 显示当前画面尺寸与线路、退出播放 |

## 播放清单

支持 HTTP 和 HTTPS 订阅、M3U 与 TXT 清单。也可以直接输入 HLS 播放清单地址。媒体播放支持 HLS、DASH 和设备可解码的常用视频格式。分辨率和帧率取决于信源、带宽和硬件。

下面的 `example.org` 是格式示例，使用时请替换成自己的媒体地址。同名频道按出现顺序合并线路，重复地址只保留一次。

```m3u
#EXTM3U
#EXTINF:-1 group-title="体育",球场直播
https://example.org/one.m3u8
#EXTINF:-1 group-title="体育",球场直播
https://example.org/two.m3u8
```

```text
体育,#genre#
球场直播,https://example.org/live.m3u8
```

- 一次管理一份清单，最大 2 MiB。新清单有效后再替换旧清单。首页创建时，如果远程订阅已超过 6 小时，会尝试刷新。应用关闭后不运行后台任务。
- 播放出错或连续缓冲 10 秒时尝试下一条线路。每轮最多尝试所有线路一次，全部失败后可以手动重试。下次播放优先尝试上次成功的线路序号。
- 订阅地址、清单和收藏保存在设备的应用私有目录。为兼容局域网服务器允许 HTTP 明文传输，优先使用可信的 HTTPS 来源。不要把带账号或令牌的地址放进代码库或问题报告。

## 本地开发

需要 JDK 17 或 21、Android SDK Platform 36 和 Build Tools 35.0.0。用 Android Studio 打开仓库，或配置好 `ANDROID_HOME` 后运行以下命令。

```sh
./gradlew testDebugUnitTest lintDebug lintRelease assembleDebug assembleRelease
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

正式包使用 `io.github.roy2651.ktv`，调试包使用 `io.github.roy2651.ktv.debug`。本地没有签名配置时，Release 构建生成未签名的 `app-release-unsigned.apk`。签名配置文件为 `signing/keystore.properties`，包含 `storeFile`（相对仓库根目录）、`keyAlias`、`storePassword` 和 `keyPassword`。请妥善备份，切勿提交签名材料。

## 正式发布

更新版本号、递增 `versionCode` 并维护 `docs/release-notes.md`。推送与应用版本一致的标签（例如 `v1.0.0`）会触发校验和构建。独立的 `release` 任务从同名 GitHub 环境读取签名材料，核验证书指纹与 APK 对齐后发布 APK、源码包和 `SHA256SUMS`。普通分支不使用正式签名。

## 代码结构

| 路径 | 职责 |
| --- | --- |
| `app/src/main/java/dev/ktv/data` | 频道、清单解析、订阅下载与原子缓存 |
| `app/src/main/java/dev/ktv/player` | Media3 生命周期、播放控制和线路重试 |
| `app/src/main/java/dev/ktv/ui` | 频道行、焦点样式和本地绘制的跑道图 |
| `app/src/main/java/dev/ktv/MainActivity.kt` | 首页、分组、收藏和订阅管理 |
| `app/src/test` | JUnit 和 Robolectric 测试，使用示例地址、本机回环服务器和测试片 |

当前版本仅按播放结果切换备用线路。节目单、后台测速和长期线路评分尚未实现。

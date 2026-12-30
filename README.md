# kTV

为安卓电视、投影仪和电视盒子设计的原生直播播放器。用遥控器上下选台，右侧自动播放。按确定全屏，按返回继续浏览，画面和声音不中断。

[版本说明](docs/release-notes.md) · [正式版下载](https://github.com/roy2651/kTV/releases/latest) · [GitHub Actions](https://github.com/roy2651/kTV/actions/workflows/android.yml)

> [**下载 kTV 2.0.0 签名版 APK**](https://github.com/roy2651/kTV/releases/download/v2.0.0/kTV-v2.0.0.apk) · Android 6.0 或以上。可直接覆盖安装 1.0.0 正式版或 2.0.0-rc.1，保留个人订阅与收藏。

![Android TV 模拟器中，第一条测试线路失效后自动切换到第二条线路播放测试片](docs/channels.png)

图中「自动切换」是用于验证换线的本地测试频道。频道数随清单更新，右侧分辨率取自播放器解码信息。

## 第一次打开

1. 安装 APK 后，kTV 先读固定清单和上次的缓存，选中第一项并开始播放。再次打开时优先恢复上次成功出画的频道。
2. 按上下键切换频道。长按确定收藏，或从顶部进入「频道分组」和「收藏」。
3. 要管理清单，按遥控器菜单键，或打开右上角的「播放源」。没有可用直播时，可在这里播放 8 秒的本地测试片，检查画面和左右声道。

## 播放源与更新

| 清单 | 如何使用 |
| --- | --- |
| 固定 | [随 APK 打包](app/src/main/assets/stations.txt)，包括卫视、地方、新闻、文体、纪录等分组。打开应用即可列出频道，直播播放仍需联网。 |
| 在线 | 默认从 [vbskycn/iptv](https://github.com/vbskycn/iptv) 的 IPv4 清单读取。优先用项目公布的 HTTPS 地址，失败后尝试 GitHub 原文件。启动或回到前台时刷新，持续使用时每 6 小时再刷新。 |
| 个人 | 可添加一个 HTTP / HTTPS 订阅、HLS 直播地址，或从设备和 U 盘导入 UTF-8 的 M3U、TXT 文件。远程个人订阅在刷新时检查是否已满 6 小时。 |

默认合并三种来源，同名频道优先保留个人清单的名称和分组，相同线路地址去重。在线清单只取指定电视分组中的域名型 HLS 地址，过滤推广视频、更新提示和不符合条件的条目。单份清单上限 2 MiB。在线和个人清单分开缓存，更新失败会保留原文件。应用关闭后没有定时服务。

进入「播放源 → 频道来源」可切换为「仅固定清单」或「仅我的订阅」。后者在添加个人清单后显示。这两种模式都不再定时请求社区清单。

在「仅固定清单」中导入订阅会切换到「仅我的订阅」。如果个人清单被删除或无法读取，单一来源模式会回到「仅固定清单」。需要社区清单时可以手动切换回合并模式。

<details>
<summary>查看来源设置与个人清单示例</summary>

![频道来源设置](docs/setup.png)

示例中的地址需要换成自己有权使用的播放地址。给同一频道写多个地址即可配置备用线路。

```m3u
#EXTM3U
#EXTINF:-1 group-title="新闻",本地新闻
https://example.org/news/main.m3u8
#EXTINF:-1 group-title="新闻",本地新闻
https://example.org/news/backup.m3u8
```

```text
新闻,#genre#
本地新闻,https://example.org/news/main.m3u8
本地新闻,https://example.org/news/backup.m3u8
```

</details>

## 遥控器

| 位置 | 按键 | 功能 |
| --- | --- | --- |
| 频道列表 | 上 / 下 | 停在频道上约 160 毫秒后自动播放，快速滚动会跳过中间频道 |
| 频道列表 | 确定 / 长按确定 | 全屏 / 切换收藏 |
| 频道列表 | 右 | 选择线路或收藏 |
| 首页 | 菜单 | 管理播放源、立即更新、播放测试片 |
| 全屏 | 上 / 下 | 在当前列表内循环换台 |
| 全屏 | 左 / 右 | 手动切换线路 |
| 全屏 | 确定 | 暂停、继续、重播或失败后重试 |
| 全屏 | 菜单 / 返回 | 查看分辨率与线路 / 回到当前频道预览 |

**自动选线**会记住实际出画的地址。失败的线路在本次使用的两分钟内排到后面。播放出错、长时间没有首帧或持续缓冲约 7 秒时尝试下一条线路。每轮最多遍历一次，全部失败后按确定重试。不会同时拉取所有频道测速。

## 数据与使用范围

kTV 使用 AndroidX Media3 播放 HLS、DASH 和设备支持的媒体格式，无需浏览器或网页播放器。播放时设备直接连接清单和媒体服务商。应用只在本机保存清单、收藏与播放偏好，清单缓存不包含直播录像。部分线路使用明文 HTTP，请优先选用可信的 HTTPS 来源，勿在仓库或问题反馈中贴出私人订阅地址。

固定清单参考 [vbskycn/iptv](https://github.com/vbskycn/iptv) 和 [iptv-org/iptv](https://github.com/iptv-org/iptv) 的公开目录。第三方频道可能受地区、时段、版权和网络条件限制，标注的频道名或清晰度可能与实际画面不同。请仅收看有权使用的内容。项目不提供运营商 IPTV 账号、付费会员或频道转播授权。

## 构建与发布

使用 JDK 17 或 21、Android SDK Platform 36 和 Build Tools 35.0.0。配置 `ANDROID_HOME` 后运行以下命令。

```sh
./gradlew testDebugUnitTest lintDebug lintRelease assembleDebug assembleRelease
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

正式包为 `io.github.roy2651.ktv`，调试包带 `.debug` 后缀，两者数据独立。未配置签名时，本地 Release 构建生成 `app-release-unsigned.apk`。本地签名从已忽略的 `signing/keystore.properties` 读取 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`。请加密备份，切勿提交签名材料。

推送到 `main` 时 GitHub Actions 测试、检查并构建调试包。正式发布时需更新版本号与版本说明、递增 `versionCode`，推送与正式版本一致的 `v主版本.次版本.修订号` 标签。独立的 `release` 环境负责签名、校验证书并发布 APK、源码压缩包和 SHA-256 校验文件。

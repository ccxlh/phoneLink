# PhoneAudioLink

把 Android 手机的系统媒体音频，通过局域网无损传到 Windows PC 播放。目标是替代 Bluetooth Audio Receiver 一类工具，规避 Windows 蓝牙 A2DP 接收端只能跑 SBC 的音质上限。

## 范围

- 只做手机到 PC 单向音频，不做麦克风、不做通话。
- 传输走 Wi-Fi 局域网，不用蓝牙、不做有线。
- 采集对象是手机整机媒体通道（USAGE_MEDIA / USAGE_GAME / USAGE_UNKNOWN）。
- 无障碍通道（TalkBack 语音）不在可捕获白名单内，一期不做。
- PC 端只做播放，一期不做虚拟声卡。

## 后续计划

见 `docs/roadmap.md`。概要：M2 音频质量核心已交付（变速重采样、节拍发送、自适应水位），弱网 Opus 暂缓；M3 PC 端形态（托盘、热键，开机自启不做）；M4 画面与声音一起投到 PC；M5 通用协议推送已交付 DLNA 与 AirPlay 1/2 音频，Cast 为候选。

## 目录

- `docs/` 协议、路线图与设计文档
- `pc/` Windows 端（.NET + WASAPI）
- `android/` Android 端（Kotlin）

## 分支约定

- `master`：PC 端主干。
- `android`：Android 端分支，只保留 `android/` 与 `docs/`。

## 构建

PC 端：

```
dotnet build pc/PhoneAudioLink.Pc/PhoneAudioLink.Pc.csproj -c Release
```

Android 端（需 JDK 21 与 Android SDK，路径写在 `android/local.properties`；release 签名密钥配置在 `android/keystore.properties`，不入库）：

```
set JAVA_HOME=D:\AI\VisualStudio\Shared\Android\openjdk\jdk-21.0.8
set GRADLE_USER_HOME=D:\AI\gradle-home
cd android
D:\AI\gradle-8.14\bin\gradle.bat assembleRelease
```

调试包用 `assembleDebug`。

## 发布 PC 端

```
dotnet publish pc/PhoneAudioLink.Pc/PhoneAudioLink.Pc.csproj -c Release -o dist/pc
```

## 使用步骤

界面分两个选项卡：「PC连接」是原有流程；「通用连接」把声音推给 DLNA / AirPlay 设备。

PC连接：

1. PC 端运行 `dist\pc\PhoneAudioLink.Pc.exe`，启动日志会打印本机 IPv4、端口（默认 47820）和日志路径。
2. 手机打开 App，点「自动查找电脑」，几秒内自动填入电脑 IP 与端口；找不到时手动输入 IP。
3. 点「开始使用」，在系统弹窗里确认投屏授权。握手成功后手机自动静音本机媒体外放，声音从电脑出来。
4. 需要长时间串流时勾选「串流期间保持屏幕常亮」，屏幕会自动变暗但保持点亮，避免系统自动锁屏断开。
5. 点停止只停止连接，不清空日志；需要排查时点「分享日志」，唤起系统分享面板把合并后的日志发给目标应用，本地日志保留，导出副本超过 5 分钟自动清理。
6. 日志位置：PC 端在 exe 同目录 `data\logs`，手机端在应用私有目录 `files/logs`。PC 端为单文件绿色程序，运行目录只有主程序 exe 和一个 `data` 文件夹，配置（`data\config.json`）与日志都归拢在 `data` 里。

通用连接：

1. 切到「通用连接」选项卡，一个协议一个按钮：DLNA（电视 / 音箱）、AirPlay（音箱 / 接收端）。
2. 点协议按钮即自动查找设备；只有一台时直接发起连接，多台时弹列表选一台。
3. 在系统弹窗里确认投屏授权，连接成功后手机自动静音，声音从设备出来；停止用页内「停止连接」。
4. 是否静音、是否保持常亮沿用「PC连接」页的勾选；日志同样走「分享日志」。

## 已知限制

- 手动锁屏（按电源键）会立即断开：Android 15 QPR1 起系统在锁屏时强制终止媒体投影会话，应用层无法绕过。通用连接的声音同样来自投屏采集，此限制对所有协议生效。
- 保持屏幕常亮会明显耗电，OLED 长时间同画面有烧屏风险。
- 微信语音的听筒模式走通话通道，抓不到；扬声器模式可以。
- 电脑防火墙需要放行 UDP 47820，否则握手会超时。
- 无障碍通道（TalkBack 语音）不在可捕获白名单内，本工具不提供读屏通道。
- DLNA：手机以 HTTP WAV 直播流供设备取流，设备自身缓冲较大，延迟明显高于 PC 连接；个别设备不支持 WAV 直播会取流失败。
- AirPlay：走社区逆向的 RAOP 协议，支持 AirPlay 1（44.1kHz 明文 PCM）与 AirPlay 2（SRP 配对加密），兼容 shairport-sync、旧款 AirPort Express 及部分 AirPlay 2 音箱；强制苹果认证或要求配对码的设备可能连不上。不做屏幕镜像。

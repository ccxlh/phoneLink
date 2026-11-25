# PhoneAudioLink

把 Android 手机的系统媒体音频，通过局域网无损传到 Windows PC 播放。目标是替代 Bluetooth Audio Receiver 一类工具，规避 Windows 蓝牙 A2DP 接收端只能跑 SBC 的音质上限。

## 范围

- 只做手机到 PC 单向音频，不做麦克风、不做通话。
- 传输走 Wi-Fi 局域网，不用蓝牙、不做有线。
- 采集对象是手机整机媒体通道（USAGE_MEDIA / USAGE_GAME / USAGE_UNKNOWN）。
- 无障碍通道（TalkBack 语音）不在可捕获白名单内，一期不做。
- PC 端只做播放，一期不做虚拟声卡。

## 目录

- `docs/` 协议与设计文档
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

Android 端（需 JDK 21 与 Android SDK，路径写在 `android/local.properties`）：

```
set JAVA_HOME=D:\AI\VisualStudio\Shared\Android\openjdk\jdk-21.0.8
set GRADLE_USER_HOME=D:\AI\gradle-home
cd android
D:\AI\gradle-8.14\bin\gradle.bat assembleDebug
```

## M0 使用步骤

1. PC 端运行 `PhoneAudioLink.Pc.exe`，记下本机局域网 IP 与端口（默认 47820）。
2. 手机打开 App，填写 PC 的 IP，点“开始使用”，在系统弹窗里确认投屏授权。
3. 手机收到 PC 的握手应答后自动静音本机媒体外放，声音从 PC 出来。
4. 点“停止”或连接断开，手机音量立即恢复。

# Salt FM

面向 **Salt Player for Windows**（SPW `1.21.0`）的纯本地私人电台（FM）插件。无需联网、无需登录，也不会改动你的音频文件。

![Salt FM](assets/preview.jpg)

## 功能

- **私人电台 & 红心电台**：打开即播，根据红心、跳过和不再播放持续选曲。
- **分类频道**：按氛围、语种、曲风、年代一键切换电台。
- **口味切换**：支持「默认 / 熟悉 / 探索」三种收听模式。
- **纯本地运行**：不联网、不改音频文件、不写播放器数据库。

## 权限

- `LIBRARY_READ`：读取本地曲库、封面与听歌记录
- `CLASS_TRANSFORM`：挂载 Salt FM 页面并控制电台播放

## 安装与构建

从 [Releases](https://github.com/Justmeowmeow/spw-fm/releases) 下载 `.spmod` 在 Salt Player 插件管理中安装；本地构建需 JDK 25：

```powershell
.\gradlew.bat plugin
```

## 许可证

[Apache License 2.0](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES.md)

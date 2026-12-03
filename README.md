# Xiaomi-NetDisk

给小米「文件管理」挂网盘的 LSPosed 模块：把 WebDAV / Samba 当成一个「存储设备」塞进首页，浏览、打开、复制、移动、上传、下载都跟本地盘一样用，第三方应用的「安全访问」也能直接选到网盘里的文件。

An LSPosed module that mounts WebDAV / SMB storage as a native device inside the Xiaomi File Manager.

## 能做什么

- **两种协议**：WebDAV（RFC 4918，`PROPFIND`/`GET`/`PUT`/`MKCOL`/`DELETE`/`MOVE`/`COPY`/`Range`）和 SMB 2/3（[smbj](https://github.com/hierynomus/smbj) 0.13，可强制加密）。支持自签证书。
- **首页卡片**：每个账号一张，带自绘图标，能显示容量就直接显示，协议不支持 quota 就显示类型名。
- **完整文件操作**：列目录、打开、重命名、删除、新建文件夹、上传、下载、复制、移动。同账号内的复制/移动优先走服务端 `COPY`/`MOVE`，失败才退回逐文件流式搬运。
- **安全访问**：第三方应用通过 SAF 选文件时能看到网盘。小文件（默认 < 64 MB）直接落到本地给普通 fd；大文件用 `openProxyFileDescriptor` + 顺序流边读边给，不落盘。
- **边读边缓存**：大文件读过的部分会缓存到本地，第二次打开直接命中。上限默认 5 GB，可在设置里调 512 MB ~ 20 GB，LRU 淘汰。
- **OpenList 联动**：地址是 OpenList 时，进入目录可以按需触发一次上游刷新（`POST /api/fs/list {"refresh": true}`），不用去网页端点刷新按钮。
- **媒体走本地 HTTP**：视频、音频这类交给内置的回环 HTTP 服务（`127.0.0.1`，带 `Range`），不落盘也能拖进度条。

## 没有独立界面

模块**没有桌面图标，也没有 Activity**（`MainActivity` 还在，但没有 launcher intent，只作调试用）。所有设置都注入到「文件管理 → 设置」里，位置在「显示设置」和「云盘设置」之间：

账号行 → 添加网盘 → 回到网盘目录时自动刷新 → 大文件按需读取 → 缓存占用上限 → 清理缓存 → 运行日志 → 配置与缓存目录。

对话框用的是文件管理自己的 `miuix.appcompat.app.AlertDialog.Builder`，长得跟系统原生完全一样。

## 环境

| 项 | 值 |
|---|---|
| 包名 | `io.github.eta.fmnet` |
| 版本 | 1.1（versionCode 3） |
| 作用域 | `com.android.fileexplorer` |
| 验证环境 | 文件管理 9.3.0.5 / Android 17 / 澎湃 OS 4.0 |
| 依赖 | LSPosed、Android 8.0+ |

只适配小米「文件管理」。其他 ROM 或第三方文件管理器无效——模块是按这个应用的类名注入的。

## 安装

预编译包见 [Releases](https://github.com/YunYanShaoKaoJiang/Xiaomi-NetDisk/releases)。

1. 安装 APK，在 LSPosed 里启用，作用域只勾「文件管理」。
2. **强制停止一次文件管理**（设置 → 应用 → 文件管理 → 强行停止），否则用的还是旧代码。
3. 打开文件管理 → 设置，应该能看到「网络存储设置」。

日志在 `/sdcard/Android/media/io.github.eta.fmnet/module.log`（512 KB 轮转），配置在同一个目录的 `config.json`。

## 构建

```sh
gradle assembleDebug            # 仓库没带 wrapper，用装好的 Gradle 或 Android Studio 打开
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`compileSdk 37` / `minSdk 26` / `targetSdk 37`，JDK 17，AGP 9 自带 Kotlin。依赖 `smbj`、`asn-one`、`mbassador`、`slf4j`、`bcprov`。

## 已知限制

- WebDAV 的 **Digest** 认证只有实现，没在真实 Digest 服务端验证过（现网用的是 Basic）。
- 删除确认弹窗里的文案还是「OTG 文件…」，因为应用按 `deviceIndex` 自己推断，模块没改。
- 目录被删掉且正停在里面时，刷新失败只会提示，不会自动退回上一级。
- 「选择目录 → 粘贴」这条链路没有完整回归过（面板能出、粘贴本身验证过）。
- 服务端不返回 `quota-available-bytes` 时首页只能显示类型名，显示不了剩余空间。

更细的开发记录见 [`docs/DESIGN.md`](docs/DESIGN.md)，测试要点见 [`docs/TESTING.md`](docs/TESTING.md)。

## 许可

MIT

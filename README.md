# fmnet · 网络存储增强

给小米 / 澎湃 OS 的「文件管理」（`com.android.fileexplorer`）挂载 **WebDAV** 与 **Samba(SMB2/3)** 的 LSPosed 模块。
挂载后网盘会以普通「存储设备」的形式出现在文件管理里，浏览、打开、复制、移动、上传下载、第三方「安全访问」
全部走原生界面。

- 包名：`io.github.eta.fmnet`
- 作用域：`com.android.fileexplorer`
- 验证环境：Redmi K100 Pro Max / Android 17 / 澎湃 OS 4.0 / 文件管理 9.3.0.5 / LSPosed 2.2.1 (API 102)

> 模块**没有桌面图标，也没有自己的界面**：所有设置都注入到「文件管理 → 设置 → 网络存储设置」里，
> 位置在「显示设置」和「云盘设置」之间。

## 功能

**文件管理内**

- 首页存储列表出现每个账号的卡片（WebDAV / Samba 图标、容量或类型名）
- 原生文件列表：排序、多选、面包屑、真实「N 项」统计
- 打开文件：媒体走本机 Range 流不落盘，其余缓存后用 FileProvider 打开
- 写入：新建文件夹、重命名、删除（含递归）、上传、下载、复制、移动
- 只读账号会拒绝写操作并提示
- 第三方「安全访问」（微信 / QQ / 邮件等）选取网盘文件

**设置（注入「文件管理 → 设置」）**

- 账号行：点按编辑（名称 / 地址 / 用户名 / 密码 / 域），带删除二次确认
- 添加网盘：WebDAV 或 Samba(SMB2/3)
- 二级「高级设置」：只读挂载、强制 SMB3 加密、允许 SMB3、允许自签名证书、OpenList 同步刷新，
  以及「测试连接」「端到端写入自检」
- 回到网盘目录时自动刷新
- 大文件按需读取：`安全访问` 打开超过阈值（默认 64 MB）的文件时边读边给，不占本地空间
- 缓存占用上限：默认 5 GB，可调 512 MB ~ 20 GB
- 清理缓存、运行日志（可查看最近 200 行）、配置与缓存目录（点按复制路径）

**大文件与缓存**

- 代理 fd 顺序读复用一条连接，208 MB 实测约 14 s（~14 MB/s）
- 读过的内容按前缀落盘缓存（`blockcache/`），同一文件第二次打开直接命中本地：
  400 MB 热读约 3.7 s（~109 MB/s）
- 缓存总量按 LRU 淘汰，单文件超过上限时只缓存到上限为止

## 环境要求

- 小米 / 澎湃 OS 自带的「文件管理」`com.android.fileexplorer`
  （模块按该应用的类名注入，其它 ROM 或其它文件管理器不适用）
- 已安装 **LSPosed**（Zygisk / Riru 均可）
- Android 8.0+（minSdk 26）

## 安装

1. 安装 APK（包名 `io.github.eta.fmnet`，无桌面图标属正常）。
2. LSPosed → 模块 → 启用「网络存储增强」。
3. 作用域只勾选「文件管理」。
4. 强制停止一次「文件管理」，再重新打开。
5. 进入 文件管理 → 设置，应看到「网络存储设置」分类。

## 构建

需要 JDK 17、Android SDK（compileSdk 37）、Gradle 9.x。

```bash
# local.properties
sdk.dir=/path/to/android-sdk

# 可选：想用自己的签名就加上这四行（没有也能构建，产物未签名）
fmnet.storeFile=keystore.jks
fmnet.storePassword=******
fmnet.keyAlias=******
fmnet.keyPassword=******

gradle assembleRelease      # 或 assembleDebug（仓库未包含 gradle wrapper）
# 产物：app/build/outputs/apk/release/app-release.apk
```

> 签名口令从 `local.properties` 或环境变量 `FMNET_STORE_FILE / FMNET_STORE_PASSWORD /
> FMNET_KEY_ALIAS / FMNET_KEY_PASSWORD` 读取，仓库里不含任何密钥。
>
> 少数环境（例如在 Android 上跑 Debian chroot、SDK 自带的 aapt2 是 x86_64）需要把 aapt2 换成
> 可在本机运行的版本，可通过 `~/.gradle/gradle.properties` 设置
> `android.aapt2FromMavenOverride=/path/to/aapt2`，不要写进项目里的 `gradle.properties`。

## 目录结构

```
app/src/main/java/io/github/eta/fmnet/
  Hooks.java        所有 Xposed hook（设置注入、列表、点击、写操作、SAF …）
  Bridge.java       虚拟路径 <-> 账号/远程路径换算、缓存、上传下载复制、顺序读流
  BlockCache.java   边读边缓存（前缀缓存、LRU、总量上限）
  Config.java       config.json 读写（跨进程共享）
  Account.java      账号模型
  WebDavFs.java     RFC 4918 客户端（PROPFIND/GET/PUT/MKCOL/DELETE/MOVE/COPY/Range）
  SmbFs.java        smbj 0.13（SMB2/3、强制加密）
  Net.java          裸 socket HTTP/1.1，分级读超时
  OpenListApi.java  OpenList /api/* 助手（登录、fs/list refresh）
  HttpStreamServer.java  本地回环 HTTP（带 Range），给外部播放器用
  Cleanup.java      清理缓存与宿主残留临时文件
  SelfTest.kt       端到端写入自检
```

配置、日志、缓存都在 `Android/media/io.github.eta.fmnet/`：

| 路径 | 内容 |
|---|---|
| `config.json` | 账号与开关 |
| `module.log` | 运行日志（512 KB 轮转） |
| `cache/` | 打开文件时的下载副本 |
| `saf/` | 小文件「安全访问」副本 |
| `blockcache/` | 大文件顺序读缓存（默认上限 5 GB） |

## 已知限制

- 只适配小米「文件管理」；其它 ROM 无效。
- WebDAV **Digest** 认证只有代码实现，未在真实 Digest 服务端验证（现网是 Basic）。
- 删除确认弹窗里的文案仍显示「OTG 文件…」（应用按卷类型推断，模块未改）。
- 目录被删且正停留在其中时，刷新失败只提示，不会自动退回上一级。

## 反馈

- 日志：`Android/media/io.github.eta.fmnet/module.log`
- 配置：同目录 `config.json`（**发送前请先删掉密码**）
- 另附：手机型号 / 系统版本 / 文件管理版本 / 复现步骤

## 第三方

- [smbj](https://github.com/hierynomus/smbj)（SMB2/3）
- [Bouncy Castle](https://www.bouncycastle.org/)（SMB3 加密）
- [mbassador](https://github.com/bennidi/mbassador)、[slf4j](https://www.slf4j.org/)（smbj 依赖）
- [XposedBridge API](https://api.xposed.info/)（编译桩，`compileOnly`）

## License

[MIT](LICENSE)

# fmnet 开发笔记

小米「文件管理」的 LSPosed 模块：把 WebDAV / SMB 挂成文件管理里的一个「存储设备」，
让浏览、打开、复制、移动、上传、下载、以及第三方应用的「安全访问」都能直接操作网盘。

新会话接手先读这一份，再读代码。

---

## 1. 基本信息

- 包名 `io.github.eta.fmnet`，LSPosed 作用域 `com.android.fileexplorer`（文件管理 9.3.0.5）。
- 目标机：Redmi K100 Pro Max / Android 17 / 澎湃 OS 4.0 / LSPosed 2.2.1 (API 102)。
- 源码：`/workspace/fmnet`（Gradle，AGP 9.4.1 内置 Kotlin；**已无 Compose / Miuix 依赖**）。
- 配置与日志：`/storage/emulated/0/Android/media/io.github.eta.fmnet/{config.json, module.log}`。
- **模块没有独立界面，也没有任何 Activity**：旧 Miuix 面板（`ui/` 里的 5 个 Compose 界面 +
  `MainActivity`）已整段删除，`app/build.gradle.kts` 里的 miuix / compose 依赖同步移除，
  APK 从 15 MB 降到 **4.3 MB**。全部设置原生注入「文件管理 → 设置 → 网络存储增强」（见第 4 节）。
- 版本 1.1（versionCode 3）。
- 反编译参考：`/workspace/femod/fe/sources`（jadx 输出，文件管理 9.3.0.5，含 obfuscated 资源名映射
  如 `res/Cq.xml` = `xml/preferences_menu_setting`）。

## 2. 构建与安装

```bash
cd /workspace/fmnet
/opt/gradle-9.7.1/bin/gradle assembleDebug --console=plain
cp app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/eta/fmnet-gradle.apk
pm install -r -g /data/local/tmp/eta/fmnet-gradle.apk     # 需 root shell
am force-stop com.android.fileexplorer                     # 让新 hook 生效
```

- `gradle.properties` 里 `android.aapt2FromMavenOverride=/workspace/tools/aapt2`
  （SDK 自带 aapt2 是 x86_64，靠 box64 代理；wrapper 会剥掉 box64 的 nftw 横幅，否则破坏 aapt2 daemon 协议）。
- 改完 `pm install` 后**必须** force-stop 文件管理，否则还是旧代码。

## 3. 代码结构

```
app/src/main/java/io/github/eta/fmnet/
  Hooks.java        所有 Xposed hook（重点）
  Bridge.java       虚拟路径 <-> 账号/远程路径的换算、缓存、上传下载复制
  Config.java       config.json 读写（跨进程共享，不能用 SharedPreferences）
  Account.java      账号模型（含 syncRefresh / safProxy 等开关）
  WebDavFs.java     RFC 4918 客户端（PROPFIND/GET/PUT/MKCOL/DELETE/MOVE/COPY/Range）
  SmbFs.java        smbj 0.13（SMB2/3，可强制加密）
  Net.java          裸 socket HTTP/1.1，含分级读超时
  OpenListApi.java  OpenList /api/* 助手（登录、fs/list refresh）
  HttpStreamServer  本地回环 HTTP（带 Range），给外部播放器用
  BlockCache.java   边读边缓存（SAF 代理 fd 顺序读落盘、LRU 淘汰、总上限）
  Cleanup.java      清理模块缓存 + 宿主残留临时文件
  SelfTest.kt       端到端写入自检（原在 ui/ 包，删面板时移到根包；唯一保留的 Kotlin 文件）
```

## 4. Hook 清单（Hooks.install 的顺序）

| Hook | 目标 | 作用 |
|---|---|---|
| `hookStorageEntries` | `HomeFileFragment.updateStorageVolumes` | 往首页盘符列表注入每个账号的卡片（自绘图标、容量或类型名） |
| `hookEntryClick` | `HomeFileFragment.handleStorageEntryClick` | 点网盘卡片 → miuix Navigator 推 `PadFileDetailFragment` |
| `hookInitStorage` | `AbsFileFragment.doInitStorage` | 把虚拟卷伪装成 deviceIndex=6 的存储 |
| `hookSmbList` | `FileFragment.getSmbFileList` | 列目录改走 `Bridge.list` + `fillChildCounts` |
| `hookClickFile` | `FileClickOperationUtils.onOperationClickFile` | 打开文件：小文件走 FileProvider，媒体走本地 HTTP |
| `hookWriteOps` | `SmbFileOperationUtil.{mkDir,delete,deleteFiles,rename,move,copyTo,download,upload}` | 写入类操作重定向到 Bridge |
| `hookBuildSizeInfo` | `ItemVOHelper.buildSizeAndTimeInfo` | 列表右侧「时间 / 大小」 |
| `hookPickVolumes` | `FileActivity.switchStorageVolumeFragment` / `onVolumeClick` | 「复制到…」面板里补上网盘 |
| `hookForceVolumePicker` | `FileActivity.handleSelectionResult` | 强制显示卷选择页（否则只有一个卷时直接跳过） |
| `hookVolumeRows` | `VHStorageVolumeView.onBind` | 卷行图标 + 容量文案 |
| `hookAutoRefresh` | `FileFragment.onResume` | 受 `Config.autoRefresh()` 控制的回前台刷新（默认关） |
| `hookVolumeSpace` | `StorageHelper.{destHasEnoughSpace,destVolumeFreeSpace,destVolumeBlockSize}` | 让「存储空间不足」不误报 |
| `hookSpaceDialog` | `Util.showSpaceNotEnoughDialog` | 诊断用：记录谁弹的空间不足 |
| `hookSingleFileTransfer` | `SingleFileTransferTask.call` | 目标在网络盘时接管单文件搬运 |
| `hookLocalCopyFile` | `LocalFileOperationUtils.copyFile` | 本地↔网盘复制/移动的总入口 |
| `hookCopyOrMoveFile` | `FileOperationManager.doCopyOrMoveFile` | 网盘内部复制/移动的总调度 |
| `hookDocumentsProvider` | `FileExplorerDocumentsProvider.{openDocument,queryDocument}` | 「安全访问」读文件：给真实 fd + 正确大小 |
| `hookPickResult` | `FileOperationManager.onPickFiles` | 把选择结果换成合法 document URI 并授权 |
| `hookSettingsEntry` | `SettingActivity$MenuSettingsFragment.onCreate` | 在「文件管理 → 设置」末尾注入「网络存储增强」分类（账号行 / 添加网盘 / 自动刷新 / 清理缓存），全部原生 preference；同时隐藏 ICP 备案号 |
| （install 时） | `Cleanup.runPendingIfRequested` | 消费 `cleanup.request`，清理宿主 `put*.tmp` |

### 设置入口注入（`hookSettingsEntry`）

模块**不再有独立界面**（MainActivity 还留着但没有 Launcher 图标，仅作调试用）：
所有设置都是原生 preference，直接长在「文件管理 → 设置」里。

1. `SettingActivity$MenuSettingsFragment.onCreate` 之后取 `getPreferenceScreen()`。
   该页来自 `R.xml.preferences_menu_setting`（资源名被混淆成 `res/Cq.xml`），
   PreferenceScreen + 若干 PreferenceCategory，末尾是 ICP 备案号（key `use_customer_filing`）。
2. **先隐藏 ICP**：`findPreference("use_customer_filing").setVisible(false)`。
   早先给 footer `setOrder(1)` 的写法会把备案号顶到「文件设置」下面，别再用。
3. 插入一个 `PreferenceCategory`（key `fmnet_category`，标题「网络存储设置」），
   **位置在「显示设置」和「云盘设置」之间**（用 `arrangeOrders` 给顶层项显式编号，
   见第 4 条下方的说明），里面按顺序 add：
   - 每个账号一个 `Preference`：标题=名称，summary=url 或 `smb://…` +
     `advancedSummary()`（只读 / SMB2/3 / SMB3 加密 / 自签证书 / 关同步刷新），
     点击打开编辑对话框（表单 + 「高级设置」入口 + 「删除」中性按钮）；
   - 「添加网盘」：先弹类型列表（WebDAV / Samba），再弹表单；
   - `CheckBoxPreference`「回到网盘目录时自动刷新」→ `Config.setAutoRefresh`；
   - `CheckBoxPreference`「大文件按需读取」→ `Config.setSafProxy`，summary 里带上当前阈值；
   - 「缓存占用上限」：ActionSheet 选 512 MB / 1 / 2 / 5（默认）/ 10 / 20 GB →
     `Config.setBlockCacheMb`，summary 实时显示「已用 X，N 个文件」；
   - 「清理缓存」：summary = `Cleanup.describe()`，点击后台跑 `Cleanup.run()` 再刷新 summary；
   - 「运行日志」：弹窗 tail 200 行（等宽、可选中）；summary 显示日志大小；
   - 「配置与缓存目录」：summary 显示路径，点按复制到剪贴板。
   顺序（「整理」后的最终版）：账号行 → 添加网盘 → 回到网盘目录时自动刷新 →
   大文件按需读取 → 缓存占用上限 → 清理缓存 → 运行日志 → 配置与缓存目录。
   原来那条「网络存储增强 <版本>」关于行已删除。
4. 账号增删改后调用 `rebuildSettings(fragment)`：先 `removePreference` 整个分类再重建，
   列表即时刷新，不用重启文件管理。
5. 对话框用宿主自己的 `miuix.appcompat.app.AlertDialog.Builder`（反射构造）：
   `setItems` 会被渲染成底部 ActionSheet、`setView` 里塞 4 个 EditText 做表单，
   视觉和系统完全一致；构造失败时回退到 `android.app.AlertDialog.Builder`。
6. 二级「高级设置」对话框（`advancedDialog`）：只读挂载、SMB 的「强制 SMB3 加密」与
   「允许 SMB3」（关掉 = `smbVersion="2"`）、WebDAV 的「允许自签名证书」与「OpenList 同步刷新」、
   以及「测试连接」。测试连接在后台线程里直接 new `WebDavFs`/`SmbFs` 并 `list("")`，
   结果写回对话框；点测试前会先把勾选状态同步进草稿账号。
   坑：测试用的是**表单当前值**，不是 `Account` 对象——地址要先 `parseAddress()` 灌进临时账号，
   否则会出现「连接失败：no protocol: /」。
7. 顶层排序只能靠 `setOrder`：`PreferenceGroup.addPreference` 会按 (order, title) 重新插入，
   直接 remove + add 挪位置是无效的（两个 order 都为 0 时位置由标题决定）；
   实测给 `file_parse_setting / encrypt_setting / display_setting / fmnet_category /
   cloud_drive_settings / <隐私分类> / use_customer_filing` 依次 setOrder 0..6，
   再 `notifyChanged()`，就能稳定落在「显示设置」和「云盘设置」之间。
   另外：**新建的 PreferenceCategory 必须先 add 到 screen 再往里塞子项**，
   未 attach 的 PreferenceGroup 没有 PreferenceManager，`addPreference` 会抛
   「Null reference used for synchronization」。
8. 坑：
   - `PreferenceCategory` 没有 `(Context)` 构造器，`newInstance` 要遍历构造器挑
     `(Context, AttributeSet[, int])` 并给后两个填 `null` / `0`。
   - `Preference$OnPreferenceClickListener` / `OnPreferenceChangeListener` 被 R8 改名
     （实为 `androidx.preference.o` 之类），一律从 setter 的参数类型反推接口再 `Proxy`。
   - `setItems` 的数组要传 `CharSequence[]`，传 `String[]` 反射匹配不到方法。
8. 实测（2026-11-04）：新增（名称+地址）、编辑（预填，SMB 多一个「域」）、删除、
   自动刷新开关写盘、清理缓存（0 B 提示）全部正常，列表即时重建，
   日志 `settings section injected, accounts=N`。
   高级页实测：WebDAV「连接成功：31 项，1295 ms」（OpenList）；SMB「连接成功：1 项，61 ms」
   （Linux 里临时起一个 `server smb encrypt = required`、`smb ports = 4450` 的 smbd 测得，
   用完即停）；只读开关勾选→保存→`config.json` `readOnly: true`，行 summary 变「· 只读」。

### 旧 Miuix 界面 → 原生 preference 对照

| 旧界面能力 | 现在的位置 |
|---|---|
| 首页账号卡片（点开编辑） | 分类下的账号行，summary 带 `advancedSummary()` |
| 添加网络存储（WebDAV / Samba） | 「添加网盘」→ 底部 ActionSheet 选类型 → 表单 |
| 删除账号（带确认弹窗） | 编辑对话框「删除」→ `confirmDelete` 二次确认 |
| 名称 / 地址 / 用户名 / 密码 / 域(SMB) | 编辑表单（SMB 地址合并成「主机[:端口]/共享名」） |
| 只读挂载 | 高级设置 |
| 强制 SMB3 加密、允许 SMB3 | 高级设置（SMB 才有） |
| 允许自签名证书、OpenList 同步刷新 | 高级设置（WebDAV 才有） |
| 测试连接 | 高级设置 |
| 端到端写入自检 | 高级设置（`SelfTest`；只读账号直接提示「写入已被拒绝」） |
| 回到前台自动刷新 | 分类里的开关（`Config.setAutoRefresh`） |
| 大文件按需读取（`safProxy`） | 分类里的开关（summary 里显示当前阈值） |
| 边读边缓存 + 上限（新增） | 「缓存占用上限」行（默认 5 GB，可调 512 MB~20 GB） |
| 清理缓存 + 结果 | 分类里的行：后台跑 `Cleanup.run()`，toast + summary 刷新 |
| 查看运行日志 | 「运行日志」弹窗（等宽、可选中，tail 200 行） |
| 配置目录 | 「配置与缓存目录」，点按复制路径 |
| 主题（跟随 / 浅色 / 深色） | **废弃**：模块已无自有界面，对话框跟随文件管理主题 |

`safCacheMb`（安全访问落盘阈值，默认 64 MB）旧界面也没暴露，现在只在 summary 里展示；
要改仍然只能编辑 `config.json`（可作为后续可选项）。

## 5. 关键数据流

### 列目录
`getSmbFileList` → `Bridge.list(vpath)` → `fs.list(true, rel)`（`refresh=true` 时先 `OpenListApi` 触发一次 refresh）
→ 构造 `FileInfo`（反射）→ `fillChildCounts` 异步补「N 项」（这一路用 `list(String)`，不触发 refresh）。

### 打开文件
`onOperationClickFile` → 文本/图片等走 `Bridge.downloadToCache` + FileProvider；
媒体走 `HttpStreamServer`（本地 127.0.0.1，带 Range，不落盘）。

### 写入（上传 / 粘贴 / 改名回退）
`WebDavFs.create()` 先把内容写到 `Bridge.tempFile("put")`（宿主私有缓存），`close()` 时才 PUT，成功后删临时文件。

### 复制 / 移动
- 同账号、目标不存在：`copyServerSide`（一次 `COPY` + `Depth: infinity`），失败才退回逐文件流式。
- 跨账号 / 其它情况：`Bridge.copy` 递归流式。
- 移动同账号：`fs.rename`（MOVE）。
- 应用侧总入口被 `doCopyOrMoveFile` 接管，避免它按 `fileType` 把网盘当本地卷而走 download。

### 「安全访问」（第三方应用选文件）
1. `onPickFiles`：网盘项原本 `Uri.parse(filePath)` 得到无 scheme 的废 URI → 改成
   `content://com.android.fileexplorer.documents/document/primary%3A…` 并 `grantUriPermission`。
2. `openDocument`：≤`safCacheMb`（默认 64 MB）落 `media/…/saf/` 返回普通文件 fd；
   超过则 `StorageManager.openProxyFileDescriptor` + `Bridge.openSeq`
   （顺序流 **+ 边读边缓存**：读过的段落盘到 `blockcache/`，第二次打开直接命中）；
   再失败退回 `createPipe` 流式。代理 fd 的 `onRead(offset,len,buf)` **必须读满长度**，
   短读会被上层当成 EOF（实测 `content read` 只拿到 4096B 就断开）。
3. `queryDocument`：大小顺序 = `knownSize`（选择时列表里显示过的）→ 缓存文件长度 → `statSizeSafe`（放开 StrictMode 的单次查询）。

## 6. 缓存位置

| 位置 | 内容 | 谁写 |
|---|---|---|
| `Android/media/io.github.eta.fmnet/cache/<账号id>/` | 打开文件时的下载副本 | `Bridge.downloadToCache` |
| `同目录/saf/` | 安全访问的副本（≤64 MB） | `Bridge.cacheTarget` |
| `同目录/blockcache/*.bin` | 代理 fd 顺序读缓存（上限默认 5 GB，LRU） | `BlockCache` |
| 宿主 `cacheDir/put*.tmp` | 上传中转，PUT 成功后即删 | `WebDavFs.create` |
| `同目录/config.json` `module.log` | 配置、日志（512 KB 轮转） | Config / L |

**清理**：设置页「清理缓存」→ `Cleanup.run()` 清前两项，并写 `cleanup.request`；
文件管理下次启动时消费该标记，清自己的 `put*.tmp`。

## 7. 服务端事实（Kernel 私人云盘）

- OpenList `v4.2.9-pr3325`（2026-11-03 构建）：`MOVE`/`COPY` 已修复，均返回 201；
  目录级 `COPY`（`Depth: infinity`）可用，3~4 秒；`.openlist-copy-*` 残留已消失。
- 仍未实现：`quota-available-bytes` / `quota-used-bytes`（容量只能显示类型名）、`PROPPATCH` 不落库。
- `GET` 302 到阿里云 OSS 预签名 URL（15 分钟），OSS 支持 Range（206），跨主机不带认证头。
- 上传约 5 MB/s；20 MB 4 秒。
- 目录延迟：OpenList 缓存上游目录，Web 刷新按钮 = `POST /api/fs/list {"refresh":true}`，
  模块已按需触发（见 `OpenListApi`）。

## 8. 踩过的坑（重要）

1. **路径规范化**：应用内部 `java.io.File` 会把 `//eta/x` 变成 `/eta/x`，
   `Bridge.canonical()` 统一，`isVirtual` 两种都认。
2. **主线程网络**：`ContentProvider.query` 在主线程跑，联网会 `NetworkOnMainThreadException`；
   `statSizeSafe` 临时放开 StrictMode，`openProxyFileDescriptor` 的回调必须放 **后台 HandlerThread**。
3. **provider 进程 context 可能为 null**：`cacheTarget` 要回退到 `Config.dir()`（media 目录），
   否则会写到 `/data/local/tmp` 失败。
4. **FUSE 下被占用的文件删不掉**：`File.delete()` 返回 false，`Cleanup` 会报「N 个文件正被占用」。
5. **不要把账号注入 `StorageHelper.getMountVolumeList`**：会让首页盘符重复，
   只在 `switchStorageVolumeFragment` 注入 + `handleSelectionResult` 强制显示卷页。
6. aapt2 / box64 见第 2 节。
7. **宿主里的 androidx.preference / miuix 被 R8 混淆**：`Preference$OnPreferenceClickListener`
   不存在，实际类型是 `androidx.preference.o`；别再按全名字符串 findClass，走方法参数类型反射。
   另外 `PreferenceCategory` 只有 `(Context, AttributeSet[, int])` 构造器；
   `setOrder` 排序会把 ICP 备案号顶到最上面（已改为直接 `setVisible(false)`）。
8. **大文件「安全访问」卡在「请稍后」**：旧实现 `onRead` 每次 `Bridge.readRange` 发一次 Range 请求。
   实测一次 128 KB Range 往返 0.77s，208 MB 要 ~1600 次 → 二十多分钟起步，客户端一直转圈。
   修法：`Bridge.SeqStream` 顺序流（`WebDavFs.openAt` 带 `Range` 只开一次连接），
   且 `onRead` 内部循环填满请求长度。实测同一文件 208,253,928 B 用时 **14.7s（~14 MB/s）**，
   每 16 MB 一条进度日志 `saf proxy 16 MB / 198 MB, … KB/s`。
9. **边读边缓存的坑**（2026-11-04 实现时踩到）：
   - 上限判断必须用「当前总量 + 本次长度」，只比本次会话写过的字节数会让上限形同虚设；
   - 每个块都 new RandomAccessFile + 重新扫目录 + 重新解析 config，会把首读从 3.6s 拖到 12.8s，
     要用常驻的 `BlockCache.Appender` + 5s 的 limit 缓存；
   - `used()` 给设置页用时要现扫目录，否则外部删文件后数字对不上；
   - 单文件超过上限时只缓存到上限为止，不能把磁盘写爆。
10. 缓存实测：400 MB 冷读 16.4s（含写缓存）、热读 3.67s（~109 MB/s，`seq done … cache=400 MB net=0 MB`）；
   上限 512 MB 时读到 600 MB 会在 512 MB 处停止缓存；两个文件超限时先淘汰最久没用的那个
   （日志 `block cache evict …`）。
11. 用 shell 复现 provider 行为时注意：文件管理退到后台/被 force-stop 后 **DNS 会被拦**
    （`UnknownHostException: openlist.kernelarchitect.cloud`），要先用 `am start` 把它拉到前台，
    否则会误判成网络代码坏了。
12. 去掉 LAUNCHER 后 `cmd package resolve-activity -c android.intent.category.LAUNCHER` 返回
   「No activity found」即已生效；桌面残留图标可能需要重启启动器 / 重装后由启动器自行刷新。

## 9. 待办 / 未回归

- 设置页原生注入已实测通过（2026-11-04）：分类、账号行、添加/编辑/删除、自动刷新开关、
  清理缓存全部可用；ICP 备案号已隐藏。
- 旧 Miuix 面板已删除（2026-11-04）：`ui/` 五个 Compose 界面 + `MainActivity` + compose 插件与依赖
  全部移除，只保留 `SelfTest.kt`；删后实测设置页照常注入、自检照常跑通。
- 可选：`safCacheMb`（安全访问落盘阈值，默认 64 MB）还没有界面入口，只能改 `config.json`。
- 上传下载的进度条 UI 未做界面回归（`Progress` 回调已接）。
- WebDAV **Digest** 只有代码实现，未在真实 Digest 服务端验证过（现网是 Basic）。
- 删除确认文案仍显示「OTG 文件…」（应用按 deviceIndex 推断，模块未改）。
- 目录被删且正停在其中时，刷新失败只提示，不会自动退回上一级。
- 「选择目录 → 粘贴」整个闭环没做过端到端回归（面板能出、粘贴本身验证过）。
- 可选改进：大文件「边读边缓存」（第二次秒开）、缓存目录容量上限自动淘汰。

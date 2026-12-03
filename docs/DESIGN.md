# 开发笔记

这份是给改代码的人看的：hook 打在哪、数据怎么流、哪些坑踩过。装和用看 README。

## 基本信息

- 包名 `io.github.eta.fmnet`，作用域 `com.android.fileexplorer`（文件管理 9.3.0.5）。
- 验证环境：Redmi K100 Pro Max / Android 17 / 澎湃 OS 4.0 / LSPosed 2.2.1 (API 102)。
- 配置与日志：`/storage/emulated/0/Android/media/io.github.eta.fmnet/{config.json, module.log}`。配置文件跨进程共享，所以不能用 SharedPreferences。
- 模块没有独立界面。旧的那套 Compose/Miuix 面板（5 个界面 + `MainActivity` 的 UI + 依赖）已整段删除，APK 从 15 MB 降到 4.3 MB；只留下 `SelfTest.kt`。

## 代码结构

```
app/src/main/java/io/github/eta/fmnet/
  Hooks.java       所有 Xposed hook
  Bridge.java      虚拟路径 <-> 账号/远程路径的换算、缓存、上传下载复制
  Config.java      config.json 读写
  Account.java     账号模型
  WebDavFs.java    RFC 4918 客户端
  SmbFs.java       smbj 0.13
  Net.java         裸 socket HTTP/1.1，分级读超时
  OpenListApi.java OpenList /api/* 助手
  HttpStreamServer 回环 HTTP，带 Range
  BlockCache.java  边读边缓存（LRU、总量上限）
  Cleanup.java     清模块缓存 + 宿主残留
  SelfTest.kt      端到端写入自检
```

## Hook 清单（按 install 顺序）

| Hook | 目标 | 作用 |
|---|---|---|
| `hookStorageEntries` | `HomeFileFragment.updateStorageVolumes` | 首页盘符列表注入账号卡片 |
| `hookEntryClick` | `HomeFileFragment.handleStorageEntryClick` | 点卡片 → 推 `PadFileDetailFragment` |
| `hookInitStorage` | `AbsFileFragment.doInitStorage` | 虚拟卷伪装成 `deviceIndex=6` |
| `hookSmbList` | `FileFragment.getSmbFileList` | 列目录走 `Bridge.list` + `fillChildCounts` |
| `hookClickFile` | `FileClickOperationUtils.onOperationClickFile` | 打开文件：小文件走 FileProvider，媒体走本地 HTTP |
| `hookWriteOps` | `SmbFileOperationUtil.*` | 写操作全部改道 `Bridge` |
| `hookBuildSizeInfo` | `ItemVOHelper.buildSizeAndTimeInfo` | 列表右侧「时间 / 大小」 |
| `hookPickVolumes` / `hookForceVolumePicker` | `FileActivity.switchStorageVolumeFragment` / `handleSelectionResult` | 「复制到…」面板补上网盘，并强制显示卷选择页 |
| `hookVolumeRows` | `VHStorageVolumeView.onBind` | 卷行图标 + 容量文案 |
| `hookAutoRefresh` | `FileFragment.onResume` | 受 `Config.autoRefresh()` 控制，默认关 |
| `hookVolumeSpace` | `StorageHelper.{destHasEnoughSpace,destVolumeFreeSpace,destVolumeBlockSize}` | 让「空间不足」不误报 |
| `hookSingleFileTransfer` | `SingleFileTransferTask.call` | 目标在网络盘时接管单文件搬运 |
| `hookLocalCopyFile` | `LocalFileOperationUtils.copyFile` | 本地 ↔ 网盘复制的总入口 |
| `hookCopyOrMoveFile` | `FileOperationManager.doCopyOrMoveFile` | 网盘内部复制/移动的调度 |
| `hookDocumentsProvider` | `FileExplorerDocumentsProvider.{openDocument,queryDocument}` | 安全访问：给真实 fd 与正确大小 |
| `hookPickResult` | `FileOperationManager.onPickFiles` | 把选择结果换成合法 document URI 并授权 |
| `hookSettingsEntry` | `SettingActivity$MenuSettingsFragment.onCreate` | 注入「网络存储设置」分类 |

## 设置页注入

全部用宿主自己的 preference，长在「文件管理 → 设置」里：

1. 拿 `getPreferenceScreen()`。这页来自 `R.xml.preferences_menu_setting`（资源名被混淆成 `res/Cq.xml`），末尾是 ICP 备案号（key `use_customer_filing`）。
2. 直接 `findPreference("use_customer_filing").setVisible(false)` 把备案号藏掉。不要用 `setOrder` 挪它，会把备案号顶到「文件设置」下面。
3. 插入一个 `PreferenceCategory`（key `fmnet_category`，「网络存储设置」），位置在「显示设置」和「云盘设置」之间。顶层顺序只能靠 `setOrder`：给 `file_parse_setting / encrypt_setting / display_setting / fmnet_category / cloud_drive_settings / <隐私分类> / use_customer_filing` 依次编号 0..6，再 `notifyChanged()`。`addPreference` 会按 (order, title) 重新插入，remove + add 挪位置是无效的。
4. 账号增删改后调 `rebuildSettings(fragment)`：整个分类 remove 再重建，列表立刻刷新，不用重启文件管理。
5. 对话框用宿主的 `miuix.appcompat.app.AlertDialog.Builder`（反射构造）：`setItems` 渲染成底部 ActionSheet，`setView` 塞表单，视觉和系统一致；构造失败回退到 `android.app.AlertDialog.Builder`。
6. 二级「高级设置」：只读挂载、SMB 强制加密 / 允许 SMB3、WebDAV 自签证书 / OpenList 同步刷新、测试连接。测试连接用的是**表单当前值**而不是 `Account` 对象，地址要先 `parseAddress()` 灌进临时账号，否则报「连接失败：no protocol: /」。

三个反射坑：

- `PreferenceCategory` 没有 `(Context)` 构造器，`newInstance` 要挑 `(Context, AttributeSet[, int])` 并给后两个补 `null` / `0`。
- 新建的分类必须**先 add 到 screen 再往里塞子项**。没 attach 的 `PreferenceGroup` 没有 `PreferenceManager`，`addPreference` 会抛 `Null reference used for synchronization`。
- `Preference$OnPreferenceClickListener` 这类接口被 R8 改名了（实际叫 `androidx.preference.o` 之类），不要按全名 `findClass`，从 setter 的参数类型反推接口再 `Proxy`。另外 `setItems` 的数组必须传 `CharSequence[]`，`String[]` 反射匹配不到。

## 数据流

**列目录**：`getSmbFileList` → `Bridge.list(vpath)` → `fs.list(true, rel)`（`refresh=true` 时先 `OpenListApi` 触发上游刷新）→ 反射构造 `FileInfo` → `fillChildCounts` 异步补「N 项」。

**打开文件**：文本、图片等走 `Bridge.downloadToCache` + FileProvider；媒体走 `HttpStreamServer`。

**写入**：`WebDavFs.create()` 先写到 `Bridge.tempFile("put")`（宿主私有缓存），`close()` 时才 PUT，成功后删临时文件。

**复制 / 移动**：同账号且目标不存在 → 服务端 `COPY`（`Depth: infinity`），失败才逐文件流式；跨账号 → `Bridge.copy` 递归；同账号移动 → `MOVE`。应用侧的总入口被 `doCopyOrMoveFile` 接管，否则它会按 `fileType` 把网盘当本地卷去 download。

**安全访问**：

1. `onPickFiles`：网盘项原本 `Uri.parse(filePath)` 得到的是无 scheme 的废 URI → 换成 `content://com.android.fileexplorer.documents/document/primary%3A…` 并 `grantUriPermission`。
2. `openDocument`：≤ `safCacheMb`（默认 64 MB）落到 `saf/` 返回普通 fd；超过则 `openProxyFileDescriptor` + `Bridge.openSeq`（顺序流 + 边读边缓存）；再失败退回 `createPipe`。
3. `queryDocument`：大小依次取 `knownSize` → 缓存文件长度 → `statSizeSafe`（放开 StrictMode 单次查询）。

## 缓存目录

| 位置 | 内容 | 谁写 |
|---|---|---|
| `cache/<账号id>/` | 打开文件时的下载副本 | `Bridge.downloadToCache` |
| `saf/` | 安全访问副本（≤ 64 MB） | `Bridge.cacheTarget` |
| `blockcache/*.bin` | 代理 fd 顺序读缓存（LRU，默认上限 5 GB） | `BlockCache` |
| 宿主 `cacheDir/put*.tmp` | 上传中转，PUT 成功后即删 | `WebDavFs.create` |
| `config.json` / `module.log` | 配置、日志（512 KB 轮转） | `Config` / `L` |

设置页「清理缓存」清前两项，并写一个 `cleanup.request` 标记，文件管理下次启动时消费它去清自己的 `put*.tmp`。

## 踩过的坑

1. **路径规范化**：应用内部 `java.io.File` 会把 `//eta/x` 压成 `/eta/x`，用 `Bridge.canonical()` 统一，`isVirtual` 两种都认。
2. **主线程网络**：`ContentProvider.query` 跑在主线程，联网直接 `NetworkOnMainThreadException`。`statSizeSafe` 临时放开 StrictMode，`openProxyFileDescriptor` 的回调必须放后台 `HandlerThread`。
3. **provider 进程 context 可能是 null**：`cacheTarget` 要回退到 `Config.dir()`，否则写到 `/data/local/tmp` 失败。
4. **FUSE 下被占用的文件删不掉**：`File.delete()` 返回 false，`Cleanup` 会报「N 个文件正被占用」。
5. **不要把账号注入 `StorageHelper.getMountVolumeList`**：首页盘符会重复。只在 `switchStorageVolumeFragment` 注入，再用 `handleSelectionResult` 强制显示卷页。
6. **代理 fd 的 `onRead(offset, len, buf)` 必须读满长度**。短读会被上层当成 EOF——实测 `content read` 只拿到 4096 B 就断了。
7. **大文件「安全访问」卡在「请稍后」**：早期每次 `onRead` 都发一次 Range 请求，实测一次 128 KB Range 往返 0.77 s，208 MB 要 1600 次。改成 `Bridge.SeqStream`（`openAt` 带 `Range`，只开一次连接）并在内部循环填满后，同一个文件 208,253,928 B 用时 14.7 s（约 14 MB/s）。
8. **边读边缓存的三个坑**：上限要用「当前总量 + 本次长度」判断，只比本次会话写过的字节数会让上限形同虚设；每个块都 new `RandomAccessFile` 并重扫目录会把首读从 3.6 s 拖到 12.8 s，要用常驻的 `BlockCache.Appender` 加 5 s 的 limit 缓存；`used()` 给设置页用时必须现扫目录，否则外部删文件后数字对不上。
9. **缓存实测**：400 MB 冷读 16.4 s（含写缓存），热读 3.67 s（约 109 MB/s）；上限 512 MB 时读 600 MB 会在 512 MB 处停止缓存，两个文件都超限时先淘汰最久没用的。
10. **用 shell 复现 provider 行为时**：文件管理退到后台或被 force-stop 后 DNS 会被拦（`UnknownHostException`），要先 `am start` 拉回前台，否则会误判成网络代码坏了。

## 服务端事实（OpenList）

- OpenList `v4.2.9-pr3325`：`MOVE`/`COPY` 已修复，返回 201，目录级 `COPY`（`Depth: infinity`）3~4 秒。
- 仍未实现：`quota-available-bytes` / `quota-used-bytes`（所以首页只能显示类型名）、`PROPPATCH` 不落库。
- `GET` 会 302 到 OSS 预签名 URL（15 分钟），OSS 支持 Range（206），跨主机不带认证头。
- 上传约 5 MB/s。

## 待办

- `safCacheMb`（安全访问落盘阈值，默认 64 MB）还没有界面入口，只能改 `config.json`。
- 上传下载的进度条没有界面回归（`Progress` 回调已接）。
- WebDAV Digest 需要在真实的 Digest 服务端上跑一遍。
- 目录被删且正停在其中时，刷新失败应该自动退回上一级。

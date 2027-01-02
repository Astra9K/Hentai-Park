## 中文

### 改进

- Android 下载遇到临时网络错误时最多自动重试两次。等待重试期间释放下载名额，列表显示倒计时。
- Android 下载页汇总下载、等待、重试和失败数量，平滑速度显示，进度数据充足时估算整批剩余时间。
- 下载进度批量写入数据库，减少频繁写入。
- Windows 同步更新版本号，x64 安装程序未签名。

### 修复

- 修复 Android 下载失败后点击继续可能无法重新启动任务的问题。

## English

### Improvements

- Android retries transient network errors up to twice. Waiting tasks release their slots and show a countdown.
- Android shows active, waiting, retrying and failed counts, smooths speed readings and estimates the time left for the batch when enough data is available.
- Batch download progress updates to reduce database writes.
- Updated the Windows version number. The x64 installer remains unsigned.

### Fixes

- Fixed an issue where tapping Resume on Android could leave a failed download stalled.

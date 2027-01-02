## 中文

### 改进

- Android 每站默认同时下载 2 个作品，保留手动设置的上限。网络受限或下载失败时减少并发，连续成功后逐步恢复。
- Android 整站下载遇到临时网络错误时会释放名额，延后自动重试一次。额外尝试限时 20 秒。
- Android 下载页和通知栏显示下载速度，进度数据充足时显示预计剩余时间。
- Windows 同步更新版本号，x64 安装程序未签名。

## English

### Improvements

- Android now downloads two works per site by default and respects custom limits. Concurrency drops on constrained networks or failures and gradually recovers after successful downloads.
- On Android, a temporary network failure during site-wide downloads frees the slot for other works. One deferred retry is allowed with a 20-second timeout.
- Android shows download speed on the downloads screen and in notifications, with an estimated time remaining when enough progress data is available.
- Windows receives a version bump. The x64 installer is unsigned.

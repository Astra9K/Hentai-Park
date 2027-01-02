## 中文

### 下载性能与稳定性

- Android 和 Windows 的共享下载核心减少了批量入队时重复访问文件系统的次数，保留下载目录冲突检查。
- Windows 整站下载使用索引查重，减少重复扫描时的等待和临时内存分配。
- 修复 Windows 并发入队时出现重复任务，以及取消或写入失败后列表仍显示未保存任务的问题。

Windows x64 安装程序未签名。

## English

### Download performance and reliability

- The shared download engine reduces filesystem calls during bulk enqueueing while retaining directory conflict checks.
- Windows uses an index to check for existing chapters during site-wide scans, reducing latency and temporary allocations.
- Fixed duplicate Windows tasks during concurrent submissions and unsaved tasks remaining visible after cancellation or a failed write.

The Windows x64 installer is unsigned.

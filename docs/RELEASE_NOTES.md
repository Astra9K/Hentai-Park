## 中文

### 改进

- 共享下载核心新增目录索引，加快大批量任务入队，同时保留目录归属、路径重叠和链接检查。
- 首次添加任务时会自动为已有下载记录建立索引，无需手动迁移。索引会占用少量额外存储空间。
- Windows x64 安装程序未签名。

## English

### Improvements

- The shared download engine now indexes directories to speed up large queues while retaining ownership, path overlap and link checks.
- Adding a task automatically indexes existing download records. No manual migration is required. The index uses some additional storage.
- The Windows x64 installer is unsigned.

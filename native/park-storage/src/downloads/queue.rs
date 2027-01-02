use super::*;
use fs2::FileExt;
use std::fs::OpenOptions;

use tempfile::NamedTempFile;

/// 每个下载持有一个系统文件锁，后台入口和前台使用同一额度，进程终止自动释放。
pub struct DownloadSlot {
    _lease: NamedTempFile,
}
#[derive(Default)]
pub struct ActiveDownloads(BTreeSet<String>);
impl ActiveDownloads {
    /// 进程退出会释放文件锁。共享锁只用来区分遗留文件与正在执行的任务。
    pub fn read(root: &Path) -> Result<Self> {
        let dir = root.join("download_workers");
        let gate = match OpenOptions::new().read(true).open(dir.join("queue.lock")) {
            Ok(file) => file,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Self::default()),
            Err(_) => return Err(Error::Unavailable),
        };
        FileExt::lock_shared(&gate).map_err(|_| Error::Unavailable)?;
        let mut owners = BTreeSet::new();
        for entry in fs::read_dir(dir).map_err(|_| Error::Unavailable)? {
            let entry = entry.map_err(|_| Error::Unavailable)?;
            let name = entry.file_name();
            let Some((owner, _)) = name
                .to_str()
                .and_then(|s| s.strip_prefix("active-"))
                .and_then(|s| s.rsplit_once('-'))
            else {
                continue;
            };
            if !entry.file_type().map_err(|_| Error::Unavailable)?.is_file() {
                return Err(Error::Invalid);
            }
            let file = match OpenOptions::new().read(true).open(entry.path()) {
                Ok(file) => file,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(_) => return Err(Error::Unavailable),
            };
            if !crate::recovery::try_lock_file(&file, false).map_err(|_| Error::Unavailable)? {
                owners.insert(owner.to_owned());
            }
        }
        Ok(Self(owners))
    }

    pub fn contains(&self, source: &str, work: &str) -> bool {
        !self.0.is_empty() && self.0.contains(&format!("{}-{}", hash(source), hash(work)))
    }
}

impl DownloadSlot {
    pub fn acquire(
        root: &Path,
        source: &str,
        work: &str,
        site_limit: usize,
        work_limit: usize,
    ) -> Result<Option<Self>> {
        let dir = root.join("download_workers");
        fs::create_dir_all(&dir).map_err(|_| Error::Unavailable)?;
        if fs::symlink_metadata(&dir)
            .map_err(|_| Error::Unavailable)?
            .file_type()
            .is_symlink()
        {
            return Err(Error::Invalid);
        }
        let gate = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(dir.join("queue.lock"))
            .map_err(|_| Error::Unavailable)?;
        FileExt::lock_exclusive(&gate).map_err(|_| Error::Unavailable)?;
        let site = hash(source);
        let owner = format!("{site}-{}", hash(work));
        let mut sites = BTreeSet::new();
        let mut works = 0;
        for entry in fs::read_dir(&dir).map_err(|_| Error::Unavailable)? {
            let entry = entry.map_err(|_| Error::Unavailable)?;
            if !entry.file_name().to_string_lossy().starts_with("active-") {
                continue;
            }
            if !entry.file_type().map_err(|_| Error::Unavailable)?.is_file() {
                return Err(Error::Invalid);
            }
            let path = entry.path();
            let file = match OpenOptions::new().read(true).write(true).open(&path) {
                Ok(f) => f,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(_) => return Err(Error::Unavailable),
            };
            if crate::recovery::try_lock_file(&file, true).map_err(|_| Error::Unavailable)? {
                drop(file);
                let _ = fs::remove_file(path);
                continue;
            }
            let name = entry.file_name();
            let name = name.to_str().ok_or(Error::Invalid)?;
            let record = name
                .strip_prefix("active-")
                .and_then(|v| v.rsplit_once('-'))
                .map(|(record, _)| record)
                .ok_or(Error::Invalid)?;
            if record == owner {
                return Ok(None);
            }
            let (s, _) = record.split_once('-').ok_or(Error::Invalid)?;
            sites.insert(s.to_owned());
            if s == site {
                works += 1;
            }
        }
        if works >= work_limit.clamp(1, 8) || works == 0 && sites.len() >= site_limit.clamp(1, 8) {
            return Ok(None);
        }
        let lease = tempfile::Builder::new()
            .prefix(&format!("active-{owner}-"))
            .tempfile_in(&dir)
            .map_err(|_| Error::Unavailable)?;
        FileExt::lock_exclusive(lease.as_file()).map_err(|_| Error::Unavailable)?;
        Ok(Some(Self { _lease: lease }))
    }
}

pub struct DownloadPlan {
    pub retry_chapter: Option<String>,
    pub retry_count: u32,
    created_at: i64,
    pub directory: PathBuf,
    pub media: String,
    pub chapters: Vec<(String, String)>,
    pub item: Value,
    pub selection: Value,
    pub quality: u32,
    pub bundle_nodes: Value,
}
impl DownloadPlan {
    fn current(&self, task: &Value, created_at: i64) -> bool {
        self.created_at == created_at
            && queued(task)
            && task["media"] == self.media
            && (self.media != "video" || task["videoSelection"] == self.selection)
            && (self.media != "bundle" || task["bundleNodes"] == self.bundle_nodes)
    }

    fn pending(&self, task: &Value, created_at: i64, chapter: &str) -> bool {
        self.current(task, created_at)
            && task["chapters"]
                .as_array()
                .is_some_and(|cs| cs.iter().any(|c| c["id"] == chapter))
            && !task["completed"]
                .as_array()
                .is_some_and(|cs| cs.iter().any(|c| c == chapter))
    }
}

fn queued(data: &Value) -> bool {
    matches!(data["status"].as_i64(), Some(0 | 1))
        && data.get("deletingChapters").is_none_or(Value::is_null)
}
/// 只监视正在传输的视频。暂停、移除或更换逻辑线路时放弃旧请求。
pub fn video_pending(
    db: &Connection,
    source: &str,
    work: &str,
    plan: &DownloadPlan,
    chapter: &str,
) -> Result<bool> {
    let (_, row, created_at) = task_version(db, &format!("{source}:{work}"), source, work)?;
    Ok(plan.media == "video" && plan.pending(&row, created_at, chapter))
}

pub fn plan(db: &Connection, source: &str, work: &str) -> Result<DownloadPlan> {
    let uid = format!("{source}:{work}");
    let (dir, task, created_at) = task_version(db, &uid, source, work)?;
    if !queued(&task) {
        return Err(Error::Unavailable);
    }
    let directory = owned_directory(db, source, work, &dir)?;
    let completed = completed_ids(&task);
    let chapters = task["chapters"]
        .as_array()
        .ok_or(Error::Invalid)?
        .iter()
        .filter(|chapter| {
            !chapter["id"]
                .as_str()
                .is_some_and(|id| completed.contains(id))
        })
        .map(|c| -> Result<(String, String)> {
            Ok((
                c["id"].as_str().ok_or(Error::Invalid)?.to_owned(),
                c["title"].as_str().ok_or(Error::Invalid)?.to_owned(),
            ))
        })
        .collect::<Result<Vec<_>>>()?;
    let mut chapters = chapters;
    if let Some(target) = task["retryChapter"].as_str() {
        if let Some(pos) = chapters.iter().position(|(id, _)| id == target) {
            let first = chapters.remove(pos);
            chapters.insert(0, first);
        }
    }
    Ok(DownloadPlan {
        retry_chapter: task["retryChapter"].as_str().map(str::to_owned),
        retry_count: task["retryCount"].as_u64().unwrap_or(0).min(10) as u32,
        created_at,
        directory,
        media: task["media"].as_str().ok_or(Error::Invalid)?.into(),
        chapters,
        item: task["item"].clone(),
        selection: task["videoSelection"].clone(),
        quality: task["videoQuality"]
            .as_u64()
            .and_then(|v| v.try_into().ok())
            .unwrap_or(0),
        bundle_nodes: task["bundleNodes"].clone(),
    })
}

pub fn with_chapter<T>(
    db: &mut Connection,
    source: &str,
    work: &str,
    chapter: &str,
    plan: &DownloadPlan,
    operation: impl FnOnce(&Path) -> Result<T>,
) -> Result<T> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let (dir, task, created_at) = task_version(&tx, &format!("{source}:{work}"), source, work)?;
    if !plan.pending(&task, created_at, chapter)
        || owned_directory(&tx, source, work, &dir)? != plan.directory
    {
        return Err(Error::Unavailable);
    }
    let dir = if plan.media == "video" {
        let single = plan.item["singleChapterId"]
            .as_str()
            .filter(|v| !v.is_empty())
            .unwrap_or("_");
        if !plan.item["chapters"]
            .as_array()
            .is_some_and(|v| !v.is_empty())
            && chapter == single
        {
            plan.directory.clone()
        } else {
            plan.directory.join(format!("episode_{}", hash(chapter)))
        }
    } else {
        plan.directory.join(hash(chapter))
    };
    if !dir.try_exists().map_err(|_| Error::Unavailable)? {
        fs::create_dir_all(&dir).map_err(|_| Error::Unavailable)?;
    }
    if !dir.is_dir() || dir.canonicalize().map_err(|_| Error::Unavailable)? != dir {
        return Err(Error::Invalid);
    }
    let result = operation(&dir)?;
    tx.commit()?;
    Ok(result)
}

pub fn change_status(db: &mut Connection, source: &str, work: &str, resume: bool) -> Result<()> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let uid = format!("{source}:{work}");
    let (_, mut t) = task(&tx, &uid, source, work)?;
    if !matches!(t["status"].as_i64(), Some(0 | 1 | 2 | 4)) || !t["deletingChapters"].is_null() {
        return Err(Error::Invalid);
    }
    write_queue_status(&tx, &uid, &mut t, resume)?;
    Ok(tx.commit()?)
}

fn write_queue_status(
    tx: &rusqlite::Transaction<'_>,
    uid: &str,
    t: &mut Value,
    resume: bool,
) -> Result<()> {
    for field in ["retryChapter", "retryCount"] {
        t.as_object_mut()
            .ok_or(Error::Invalid)?
            .remove(field);
    }
    t["status"] = Value::from(if resume { 0 } else { 2 });
    t["error"] = Value::Null;
    reconcile(t)?;
    tx.execute(
        "UPDATE download_tasks SET json=? WHERE uid=?",
        params![t.to_string(), uid],
    )?;
    Ok(())
}

/// 在同一事务中重新核实每项状态，陈旧窗口不能重新启动已完成的下载。
pub fn change_queue_batch(
    db: &mut Connection,
    targets: &[(String, String)],
    resume: bool,
) -> Result<Vec<(String, String)>> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let mut changed = Vec::new();
    for (source, work) in targets {
        let uid = format!("{source}:{work}");
        let mut item = match task(&tx, &uid, source, work) {
            Ok((_, item)) => item,
            Err(Error::Unavailable) => continue,
            Err(other) => return Err(other),
        };
        let eligible = match item["status"].as_i64() {
            Some(0 | 1) => !resume,
            Some(2 | 4) => resume,
            _ => false,
        };
        if eligible && item["deletingChapters"].is_null() {
            write_queue_status(&tx, &uid, &mut item, resume)?;
            changed.push((source.clone(), work.clone()));
        }
    }
    tx.commit()?;
    Ok(changed)
}
/// Defer a chapter that failed with a transient error. Never revives a paused,
/// deleted or superseded task.
pub fn defer_retry(
    db: &mut Connection,
    source: &str,
    work: &str,
    chapter: &str,
    retry_count: u32,
    plan: &DownloadPlan,
) -> Result<bool> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let uid = format!("{source}:{work}");
    let (_, mut t, created_at) = task_version(&tx, &uid, source, work)?;
    let current = plan.pending(&t, created_at, chapter) && t["deletingChapters"].is_null();
    if current {
        t["retryChapter"] = Value::from(chapter);
        t["retryCount"] = Value::from(retry_count);
        t["status"] = Value::from(0);
        t.as_object_mut().ok_or(Error::Invalid)?.remove("transfer");
        tx.execute(
            "UPDATE download_tasks SET json=? WHERE uid=?",
            params![t.to_string(), uid],
        )?;
    }
    tx.commit()?;
    Ok(current)
}

pub fn record_failure(
    db: &mut Connection,
    source: &str,
    work: &str,
    plan: Option<&DownloadPlan>,
    error: &str,
) -> Result<bool> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let uid = format!("{source}:{work}");
    let (_, mut t, created_at) = task_version(&tx, &uid, source, work)?;
    let current = plan.map_or_else(|| queued(&t), |plan| plan.current(&t, created_at));
    if current {
        t["status"] = Value::from(4);
        t["error"] = Value::from(error);
        tx.execute(
            "UPDATE download_tasks SET json=? WHERE uid=?",
            params![t.to_string(), uid],
        )?;
    }
    tx.commit()?;
    Ok(current)
}

/// Flush coalesced live counters in one write transaction.
/// Stale, paused, deleted, completed or superseded rows are ignored.
pub fn record_progress_batch(
    db: &mut Connection,
    entries: &[(String, String, String, u64, u64, u64)],
) -> Result<usize> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let mut written = 0;
    for (source, work, chapter, done, total, bytes) in entries {
        let uid = format!("{source}:{work}");
        let Ok((_, mut row, _)) = task_version(&tx, &uid, source, work) else {
            continue;
        };
        if !matches!(row["status"].as_i64(), Some(0 | 1)) || !row["deletingChapters"].is_null() {
            continue;
        }
        let known = row["chapters"]
            .as_array()
            .is_some_and(|cs| cs.iter().any(|c| c["id"] == chapter.as_str()));
        let done_already = row["completed"]
            .as_array()
            .is_some_and(|cs| cs.iter().any(|c| c == chapter.as_str()));
        if !known || done_already {
            continue;
        }
        row["transfer"] = serde_json::json!({
            "chapter": chapter, "done": done, "total": total, "bytes": bytes
        });
        tx.execute(
            "UPDATE download_tasks SET json=? WHERE uid=?",
            params![row.to_string(), uid],
        )?;
        written += 1;
    }
    tx.commit()?;
    Ok(written)
}

/// 传输中的计数独立于已落盘的章节，重试时按实际复用的文件重新计算。
pub fn record_progress(
    db: &mut Connection,
    source: &str,
    work: &str,
    chapter: &str,
    plan: &DownloadPlan,
    done: u64,
    total: u64,
    bytes: u64,
) -> Result<()> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let uid = format!("{source}:{work}");
    let (_, mut row, created_at) = task_version(&tx, &uid, source, work)?;
    if !plan.pending(&row, created_at, chapter) {
        return Err(Error::Unavailable);
    }
    row["transfer"] = serde_json::json!({
        "chapter": chapter, "done": done, "total": total, "bytes": bytes
    });
    tx.execute(
        "UPDATE download_tasks SET json=? WHERE uid=?",
        params![row.to_string(), uid],
    )?;
    tx.commit()?;
    Ok(())
}
/// 文件已完整同步后才添加到 completed。重启可重用已写文件，部分章节不会标成完成。
pub fn finish_chapter(
    db: &mut Connection,
    source: &str,
    work: &str,
    chapter: &str,
    bytes: u64,
    video_file: Option<&str>,
    plan: &DownloadPlan,
) -> Result<bool> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let uid = format!("{source}:{work}");
    let (_, mut t, created_at) = task_version(&tx, &uid, source, work)?;
    if !plan.pending(&t, created_at, chapter) {
        return Err(Error::Unavailable);
    }
    if t["completed"].is_null() {
        t["completed"] = serde_json::json!([]);
    }
    if let Some(path) = video_file {
        if t["media"] != "video"
            || !Path::new(path)
                .components()
                .all(|c| matches!(c, Component::Normal(_)))
        {
            return Err(Error::Invalid);
        }
        t["videoFiles"][chapter] = Value::from(path);
    }
    let completed = t["completed"].as_array_mut().ok_or(Error::Invalid)?;
    if !completed.iter().any(|c| c == chapter) {
        completed.push(serde_json::json!(chapter));
        t["bytes"] = Value::from(t["bytes"].as_u64().unwrap_or(0).saturating_add(bytes));
        if !t["chapterBytes"].is_object() {
            t["chapterBytes"] = serde_json::json!({});
        }
        t["chapterBytes"][chapter] = Value::from(bytes);
    }
    t.as_object_mut().ok_or(Error::Invalid)?.remove("transfer");
    t["error"] = Value::Null;
    let finished = reconcile(&mut t)?;
    for field in ["retryChapter", "retryCount"] {
        t.as_object_mut()
            .ok_or(Error::Invalid)?
            .remove(field);
    }
    tx.execute(
        "UPDATE download_tasks SET json=? WHERE uid=?",
        params![t.to_string(), uid],
    )?;
    tx.commit()?;
    Ok(finished)
}

#[cfg(test)]
mod replan_tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn deferred_work_survives_reopen_but_cannot_revive_paused_work() {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("park.db");
        let mut db = crate::desktop::open(&path).unwrap();
        let tx = db.transaction().unwrap();
        enqueue_chapters(
            &tx,
            "test",
            &json!({"id":"1","title":"sample"}),
            &[json!({"id":"a","title":"page"})],
            &temp.path().join("downloads"),
            "comic",
            None,
            1,
        )
        .unwrap();
        tx.commit().unwrap();
        let first = plan(&db, "test", "1").unwrap();
        defer_retry(&mut db, "test", "1", "a", 1, &first).unwrap();
        drop(db);
        let mut db = crate::desktop::open(&path).unwrap();
        let retry = plan(&db, "test", "1").unwrap();
        assert_eq!(retry.retry_chapter.as_deref(), Some("a"));
        change_status(&mut db, "test", "1", false).unwrap();
        defer_retry(&mut db, "test", "1", "a", 1, &first).unwrap();
        assert!(matches!(plan(&db, "test", "1"), Err(Error::Unavailable)));
        change_status(&mut db, "test", "1", true).unwrap();
        let resumed = plan(&db, "test", "1").unwrap();
        assert!(resumed.retry_chapter.is_none());
        defer_retry(&mut db, "test", "1", "a", 1, &resumed).unwrap();
        assert!(finish_chapter(&mut db, "test", "1", "a", 42, None, &resumed).unwrap());
        assert!(task(&db, "test:1", "test", "1").unwrap().1["retryChapter"].is_null());
    }

    #[test]
    fn mid_flight_enqueued_chapters_are_picked_up_on_replan() {
        let dir = tempfile::tempdir().unwrap();
        let mut db = crate::desktop::open(&dir.path().join("test.db")).unwrap();
        let root = dir.path().join("downloads");
        {
            let tx = db
                .transaction_with_behavior(TransactionBehavior::Immediate)
                .unwrap();
            enqueue_chapters(
                &tx,
                "wnacg",
                &json!({"id": "w1", "title": "Work 1"}),
                &[json!({"id": "c1", "title": "Ch 1"})],
                &root,
                "comic",
                None,
                1000,
            )
            .unwrap();
            tx.commit().unwrap();
        }
        let first_plan = plan(&db, "wnacg", "w1").unwrap();
        assert_eq!(first_plan.chapters.len(), 1);

        // User appends c2 while c1 is downloading.
        {
            let tx = db
                .transaction_with_behavior(TransactionBehavior::Immediate)
                .unwrap();
            enqueue_chapters(
                &tx,
                "wnacg",
                &json!({"id": "w1", "title": "Work 1"}),
                &[json!({"id": "c2", "title": "Ch 2"})],
                &root,
                "comic",
                None,
                1001,
            )
            .unwrap();
            tx.commit().unwrap();
        }

        let finished =
            finish_chapter(&mut db, "wnacg", "w1", "c1", 512, None, &first_plan).unwrap();
        assert!(!finished);

        let next_plan = plan(&db, "wnacg", "w1").unwrap();
        let ids: Vec<&str> = next_plan
            .chapters
            .iter()
            .map(|(id, _)| id.as_str())
            .collect();
        assert_eq!(ids, vec!["c2"]);

        // Pausing turns plan() into Unavailable instead of a storage error.
        change_status(&mut db, "wnacg", "w1", false).unwrap();
        assert!(matches!(plan(&db, "wnacg", "w1"), Err(Error::Unavailable)));
    }

    #[test]
    fn retry_chapter_runs_first_and_batch_progress_ignores_stale_rows() {
        let temp = tempfile::tempdir().unwrap();
        let mut db = crate::desktop::open(&temp.path().join("p.db")).unwrap();
        let tx = db.transaction().unwrap();
        enqueue_chapters(
            &tx,
            "test",
            &json!({"id":"w","title":"w"}),
            &[json!({"id":"c1","title":"1"}), json!({"id":"c2","title":"2"})],
            &temp.path().join("downloads"),
            "comic",
            None,
            10,
        )
        .unwrap();
        tx.commit().unwrap();
        let first_plan = plan(&db, "test", "w").unwrap();
        assert_eq!(first_plan.chapters[0].0, "c1");
        assert!(defer_retry(&mut db, "test", "w", "c2", 1, &first_plan).unwrap());
        let next = plan(&db, "test", "w").unwrap();
        assert_eq!(next.chapters[0].0, "c2");
        assert_eq!(next.retry_count, 1);

        let rows = vec![
            ("test".to_string(), "w".to_string(), "c2".to_string(), 3, 10, 4096),
            ("test".to_string(), "w".to_string(), "missing".to_string(), 1, 1, 10),
        ];
        assert_eq!(record_progress_batch(&mut db, &rows).unwrap(), 1);
        change_status(&mut db, "test", "w", false).unwrap();
        assert_eq!(record_progress_batch(&mut db, &rows).unwrap(), 0);
        assert!(!defer_retry(&mut db, "test", "w", "c2", 2, &next).unwrap());
    }
}

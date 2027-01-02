use super::*;

// Recheck on each validation: a link or mount can change without a SQL write.
// Only a complete, unambiguous listing also proves that absent siblings cannot
// alias the target. Otherwise fall back to individual ownership checks.
fn plain_siblings(parent: &Path) -> bool {
    let entries = match fs::read_dir(parent) {
        Ok(entries) => entries,
        Err(e) => return e.kind() == std::io::ErrorKind::NotFound,
    };
    for entry in entries {
        let Ok(entry) = entry else { return false };
        if !entry.file_type().is_ok_and(|t| t.is_dir()) {
            return false;
        }
        #[cfg(windows)]
        {
            use std::os::windows::fs::MetadataExt;
            if !entry
                .metadata()
                .is_ok_and(|m| m.file_attributes() & 0x400 == 0)
            {
                return false;
            }
        }
    }
    true
}

fn sibling_hash(name: &str) -> bool {
    name.len() == 64
        && name
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
}

/// 基线在每条任务记录内保存所选卷。只在能够确认卷、站点和作品归属后操作文件。
pub fn owned_directory(db: &Connection, source: &str, work: &str, dir: &Path) -> Result<PathBuf> {
    let base = dir.parent().and_then(Path::parent).ok_or(Error::Invalid)?;
    let source_dir = hash(source);
    let work_dir = hash(work);
    if !dir.is_absolute()
        || dir.components().any(|c| c == Component::ParentDir)
        || base.join(&source_dir).join(&work_dir) != dir
    {
        return Err(Error::Invalid);
    }
    let base = base.canonicalize().map_err(|_| Error::Unavailable)?;
    if !base.is_dir() {
        return Err(Error::Unavailable);
    }
    let real = base.join(source_dir).join(&work_dir);
    for path in [real.parent().ok_or(Error::Invalid)?, &real] {
        match fs::symlink_metadata(path) {
            Ok(meta) if meta.is_dir() && path.canonicalize().ok().as_deref() == Some(path) => (),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
            Ok(_) => return Err(Error::Invalid),
            Err(_) => return Err(Error::Unavailable),
        }
    }
    let parent = real.parent().ok_or(Error::Invalid)?;
    let prefix = parent
        .to_str()
        .map(|s| format!("{s}{}", std::path::MAIN_SEPARATOR));
    let mut plain = None;
    let mut other = db.prepare_cached("SELECT dir FROM download_tasks WHERE uid != ?1")?;
    let mut rows = other.query([format!("{source}:{work}")])?;
    while let Some(row) = rows.next()? {
        // Compare borrowed SQLite text before allocating or touching the filesystem.
        // Never skip equal, nested, noncanonical or legacy paths.
        let raw = row.get_ref(0)?.as_str().map_err(|_| Error::Invalid)?;
        if let Some(name) = prefix.as_ref().and_then(|p| raw.strip_prefix(p.as_str())) {
            if name != work_dir
                && sibling_hash(name)
                && *plain.get_or_insert_with(|| plain_siblings(parent))
            {
                continue;
            }
        }
        let path = Path::new(raw);
        if dir.starts_with(path) || path.starts_with(dir) {
            return Err(Error::Invalid);
        }
        if let Ok(path) = path.canonicalize() {
            if real.starts_with(&path) || path.starts_with(&real) {
                return Err(Error::Invalid);
            }
        }
    }
    Ok(real)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn siblings_do_not_hide_conflicts() {
        let root = tempfile::tempdir().unwrap();
        let base = root.path().canonicalize().unwrap();
        let dir = base.join(hash("site")).join(hash("work"));
        let parent = dir.parent().unwrap();
        let sibling = parent.join(hash("other"));
        let db = Connection::open_in_memory().unwrap();
        db.execute_batch("CREATE TABLE download_tasks(uid TEXT PRIMARY KEY, dir TEXT NOT NULL)")
            .unwrap();
        let check = || owned_directory(&db, "site", "work", &dir);
        let set_other = |path: &Path| {
            db.execute(
                "INSERT OR REPLACE INTO download_tasks VALUES ('site:other', ?1)",
                [path.to_str().unwrap()],
            )
            .unwrap();
        };
        set_other(&sibling);
        assert_eq!(check().unwrap(), dir);
        fs::create_dir_all(&dir).unwrap();
        fs::create_dir(&sibling).unwrap();
        assert_eq!(check().unwrap(), dir);
        for path in [&dir, parent, &dir.join("child")] {
            set_other(path);
            assert!(matches!(check(), Err(Error::Invalid)));
        }
        set_other(&sibling);
        assert_eq!(check().unwrap(), dir);
        #[cfg(unix)]
        {
            fs::remove_dir(&sibling).unwrap();
            std::os::unix::fs::symlink(&dir, &sibling).unwrap();
            assert!(matches!(check(), Err(Error::Invalid)));
        }
    }
}

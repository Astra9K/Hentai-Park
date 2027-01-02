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

// Only exact lowercase hash suffixes may be skipped. Legacy or malformed
// paths sort into the empty group, which is always checked.
macro_rules! directory_group {
    () => {
        "CASE WHEN typeof(dir)='text' AND instr(dir,char(0))=0
          AND length(substr(dir,-64))=64
          AND substr(dir,-64) NOT GLOB '*[^0-9a-f]*'
          THEN substr(dir,1,length(dir)-64) ELSE '' END"
    };
}

pub(super) fn ensure_directory_index(db: &Connection) -> Result<()> {
    db.prepare_cached(concat!(
        "CREATE INDEX IF NOT EXISTS download_directory_group_v1 ON download_tasks(",
        directory_group!(),
        ",dir)"
    ))?
    .execute([])?;
    Ok(())
}

// Two disjoint range scans exclude ordinary siblings. Keep the exact
// destination even if the directory does not exist yet.
const CANDIDATES: &str = concat!(
    "SELECT dir FROM download_tasks WHERE uid != ?1 AND ",
    directory_group!(),
    " < ?2",
    " UNION ALL SELECT dir FROM download_tasks WHERE uid != ?1 AND ",
    directory_group!(),
    " > ?2",
    " UNION ALL SELECT dir FROM download_tasks WHERE uid != ?1 AND ",
    directory_group!(),
    " = ?2 AND dir = ?3"
);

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
    let uid = format!("{source}:{work}");
    let mut other;
    let mut rows = if let Some(prefix) = parent.to_str().filter(|_| plain_siblings(parent)) {
        let prefix = format!("{prefix}{}", std::path::MAIN_SEPARATOR);
        other = db.prepare_cached(CANDIDATES)?;
        other.query(params![uid, prefix, real.to_str().ok_or(Error::Invalid)?])?
    } else {
        other = db.prepare_cached("SELECT dir FROM download_tasks WHERE uid != ?1")?;
        other.query([uid])?
    };
    while let Some(row) = rows.next()? {
        let raw = row.get_ref(0)?.as_str().map_err(|_| Error::Invalid)?;
        let path = Path::new(raw);
        if dir.starts_with(path)
            || path.starts_with(dir)
            || real.starts_with(path)
            || path.starts_with(&real)
        {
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
    fn indexed_lookup_preserves_legacy_and_conflicting_paths() {
        let db = Connection::open_in_memory().unwrap();
        db.execute_batch("CREATE TABLE download_tasks(uid TEXT PRIMARY KEY, dir TEXT NOT NULL)")
            .unwrap();
        let prefix = "/downloads/site/";
        let target = format!("{prefix}{}", hash("a"));
        let paths = [
            target.clone(),
            format!("{prefix}{}", hash("b")),
            format!("{prefix}{}", hash("b").to_uppercase()),
            format!("{prefix}{}", "z".repeat(64)),
            format!("{target}/child"),
            format!("{prefix}{}\0", hash("c")),
            format!("/other/{}", hash("a")),
        ];
        for (i, path) in paths.iter().enumerate() {
            db.execute(
                "INSERT INTO download_tasks VALUES (?1,?2)",
                params![i.to_string(), path],
            )
            .unwrap();
        }
        ensure_directory_index(&db).unwrap();
        let mut stmt = db.prepare(CANDIDATES).unwrap();
        let actual = stmt
            .query_map(params!["new", prefix, target], |r| r.get::<_, String>(0))
            .unwrap()
            .collect::<rusqlite::Result<HashSet<_>>>()
            .unwrap();
        let mut expected = HashSet::from(paths);
        expected.remove(&format!("{prefix}{}", hash("b")));
        assert_eq!(actual, expected);
    }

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
        ensure_directory_index(&db).unwrap();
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
        set_other(&dir);
        assert!(matches!(check(), Err(Error::Invalid)));
        set_other(&sibling);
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

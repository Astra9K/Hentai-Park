use semver::Version;
use serde_json::Value;

const GITHUB: &str = "https://github.com/Astra9K/Hentai-Park/releases";
#[derive(Debug)]
pub struct InvalidRelease;
#[derive(Clone)]
pub struct ReleaseAsset {
    pub name: String,
    pub url: String,
    pub size: u64,
    pub sha256: String,
}
#[derive(Clone)]
pub struct Release {
    pub version: String,
    pub url: String,
    pub notes: String,
    pub downgrade: bool,
    pub prerelease: bool,
    assets: Vec<ReleaseAsset>,
}
// GitHub marks fork.N builds as regular releases despite the SemVer suffix.
fn fork_version(version: &Version) -> bool {
    version
        .pre
        .as_str()
        .strip_prefix("fork.")
        .is_some_and(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()))
}

impl Release {
    pub fn parse_any(payload: &Value, current: &str) -> Result<Option<Self>, InvalidRelease> {
        let current = Version::parse(current).map_err(|_| InvalidRelease)?;
        if payload.is_null() || payload.as_object().is_some_and(|o| o.is_empty()) {
            return Ok(None);
        }
        if payload["draft"].as_bool().ok_or(InvalidRelease)? {
            return Ok(None);
        }
        let payload_prerelease = payload["prerelease"].as_bool().ok_or(InvalidRelease)?;
        let tag = payload["tag_name"].as_str().ok_or(InvalidRelease)?;
        let text = tag.strip_prefix('v').unwrap_or(tag);
        let mut version = Version::parse(text).map_err(|_| InvalidRelease)?;
        let prerelease = payload_prerelease || (!version.pre.is_empty() && !fork_version(&version));
        let url = format!("{GITHUB}/tag/{tag}");
        if payload["html_url"] != url {
            return Err(InvalidRelease);
        }
        let notes = match &payload["body"] {
            Value::Null => "",
            Value::String(s) => s,
            _ => return Err(InvalidRelease),
        };
        let mut current = current;
        current.build = semver::BuildMetadata::EMPTY;
        version.build = semver::BuildMetadata::EMPTY;
        let assets = payload["assets"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|row| ReleaseAsset::parse(row, tag, text))
            .collect();
        Ok(Some(Self {
            version: text.into(),
            url,
            notes: notes.into(),
            downgrade: version < current,
            prerelease,
            assets,
        }))
    }
    pub fn parse(payload: &Value, current: &str) -> Result<Option<Self>, InvalidRelease> {
        let Some(release) = Self::parse_any(payload, current)? else {
            return Ok(None);
        };
        let mut version = Version::parse(&release.version).map_err(|_| InvalidRelease)?;
        let mut current = Version::parse(current).map_err(|_| InvalidRelease)?;
        version.build = semver::BuildMetadata::EMPTY;
        let current_has_build = !current.build.is_empty();
        current.build = semver::BuildMetadata::EMPTY;
        if release.prerelease
            || version == current
            || (release.downgrade
                && (fork_version(&current) || (current.pre.is_empty() && !current_has_build)))
        {
            return Ok(None);
        }
        Ok(Some(release))
    }
    pub fn compare_version(&self, other: &Self) -> std::cmp::Ordering {
        Version::parse(&self.version)
            .unwrap()
            .cmp(&Version::parse(&other.version).unwrap())
    }
    pub fn apk(&self, abis: &[String]) -> Option<&ReleaseAsset> {
        abis.iter()
            .map(String::as_str)
            .chain(std::iter::once("universal"))
            .filter(|abi| matches!(*abi, "arm64-v8a" | "armeabi-v7a" | "x86_64" | "universal"))
            .find_map(|abi| {
                self.assets.iter().find(|a| {
                    let short = match abi {
                        "arm64-v8a" => "arm64",
                        "armeabi-v7a" => "armv7",
                        other => other,
                    };
                    a.name == format!("HentaiPark-{}-{short}.apk", self.version)
                        || a.name.ends_with(&format!("-{abi}.apk"))
                })
            })
    }
    pub fn package(&self, platform: &str) -> Option<&ReleaseAsset> {
        let mut matches = self.assets.iter().filter(|asset| match platform {
            "macos-installer" => asset.name.ends_with("-macos-universal-unsigned.pkg"),
            "macos" => asset.name.ends_with("-macos-universal-adhoc.zip"),
            "ios" => asset.name.ends_with("-ios-arm64-unsigned.ipa"),
            "windows-x64-setup" => {
                asset.name == format!("HentaiPark-{}-x64.exe", self.version)
                    || asset.name.ends_with("-windows-x64-setup.exe")
                    || asset.name.ends_with("-windows-x64-setup-unsigned.exe")
            }
            "windows-x64-portable" => {
                asset.name == format!("HentaiPark-{}-x64.zip", self.version)
                    || asset.name.ends_with("-windows-x64-portable.zip")
                    || asset.name.ends_with("-windows-x64-portable-unsigned.zip")
            }
            "windows-arm64-setup" => {
                asset.name.ends_with("-windows-arm64-setup.exe")
                    || asset.name.ends_with("-windows-arm64-setup-unsigned.exe")
            }
            "windows-arm64-portable" => {
                asset.name == format!("HentaiPark-{}-arm64.zip", self.version)
                    || asset.name.ends_with("-windows-arm64-portable.zip")
                    || asset.name.ends_with("-windows-arm64-portable-unsigned.zip")
            }
            "linux-amd64" => asset.name.ends_with("_amd64.deb"),
            _ => false,
        });
        let asset = matches.next()?;
        matches.next().is_none().then_some(asset)
    }
    pub fn localized_notes(&self, chinese: bool) -> String {
        let text = self.notes.replace("\r\n", "\n");
        let section = |name: &str| -> Option<Vec<&str>> {
            let mut lines = text.lines();
            lines.find(|l| {
                l.strip_prefix("##")
                    .is_some_and(|s| s.starts_with(char::is_whitespace) && s.trim() == name)
            })?;
            Some(lines.take_while(|l| !l.starts_with("## ")).collect())
        };
        let first = if chinese { "中文" } else { "English" };
        section(first)
            .or_else(|| section(if chinese { "English" } else { "中文" }))
            .unwrap_or_else(|| text.lines().collect())
            .join("\n")
            .trim()
            .to_owned()
    }
}
impl ReleaseAsset {
    fn parse(row: &Value, tag: &str, version: &str) -> Option<Self> {
        let name = row["name"].as_str()?;
        let valid_build = |n: &str| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit());
        if let Some(tail) = name.strip_prefix(&format!("HentaiPark-{version}-")) {
            if !matches!(
                tail,
                "x64.exe" | "arm64.apk" | "armv7.apk" | "x86_64.apk" | "x64.zip" | "arm64.zip"
            ) {
                let package = match tail.split_once('-')? {
                    (n, package) if valid_build(n) => package,
                    _ if fork_version(&Version::parse(version).ok()?) => tail,
                    _ => return None,
                };
                if !matches!(
                    package,
                    "android-arm64-v8a.apk"
                        | "android-armeabi-v7a.apk"
                        | "android-x86_64.apk"
                        | "android-universal.apk"
                        | "windows-x64-setup.exe"
                        | "windows-x64-setup-unsigned.exe"
                        | "windows-x64-portable.zip"
                        | "windows-x64-portable-unsigned.zip"
                        | "windows-arm64-setup.exe"
                        | "windows-arm64-setup-unsigned.exe"
                        | "windows-arm64-portable.zip"
                        | "windows-arm64-portable-unsigned.zip"
                        | "ios-arm64-unsigned.ipa"
                        | "macos-universal-unsigned.pkg"
                        | "macos-universal-adhoc.zip"
                ) {
                    return None;
                }
            }
        } else {
            let build = name
                .strip_prefix(&format!("hentai-park_{version}-"))?
                .strip_suffix("_amd64.deb")?;
            if !valid_build(build) {
                return None;
            }
        }
        let url = format!("{GITHUB}/download/{tag}/{name}");
        let size = row["size"]
            .as_u64()
            .filter(|v| (1..=2_147_483_648).contains(v))?;
        let sha256 = row["digest"].as_str()?.strip_prefix("sha256:")?;
        if row["browser_download_url"] != url
            || sha256.len() != 64
            || !sha256.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return None;
        }
        Some(Self {
            name: name.into(),
            url,
            size,
            sha256: sha256.to_ascii_lowercase(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn release(tag: &str, prerelease: bool) -> Value {
        json!({
            "draft": false,
            "prerelease": prerelease,
            "tag_name": tag,
            "html_url": format!("https://github.com/Astra9K/Hentai-Park/releases/tag/{tag}"),
            "body": "## 中文\n\n### 改进\n\n- test",
            "assets": []
        })
    }

    #[test]
    fn installer_is_never_used_as_a_portable_archive() {
        let mut doc = release("v0.20.4", false);
        let name = "HentaiPark-0.20.4-x64.exe";
        doc["assets"] = json!([{"name": name, "size": 123, "digest": format!("sha256:{}", "b".repeat(64)),
            "browser_download_url":format!("{GITHUB}/download/v0.20.4/{name}")}]);
        let found = Release::parse(&doc, "0.20.3").unwrap().unwrap();
        assert_eq!(found.package("windows-x64-setup").unwrap().name, name);
        assert!(found.package("windows-x64-portable").is_none());
        assert!(found.package("windows-arm64-setup").is_none());
    }

    #[test]
    fn short_release_names_match_only_the_requested_platform() {
        let mut doc = release("v0.20.4", false);
        let files = [
            "arm64.apk",
            "armv7.apk",
            "x86_64.apk",
            "x64.zip",
            "arm64.zip",
            "unknown.apk",
        ];
        doc["assets"] = json!(files.map(|suffix| {
            let name = format!("HentaiPark-0.20.4-{suffix}");
            json!({"name":name, "size":42, "digest":format!("sha256:{}", "b".repeat(64)),
                   "browser_download_url":format!("{GITHUB}/download/v0.20.4/{name}")})
        }));
        let found = Release::parse(&doc, "0.20.0-fork.3").unwrap().unwrap();
        assert_eq!(found.assets.len(), 5);
        for (abi, suffix) in [
            ("arm64-v8a", "arm64.apk"),
            ("armeabi-v7a", "armv7.apk"),
            ("x86_64", "x86_64.apk"),
        ] {
            assert_eq!(
                found.apk(&[abi.into()]).unwrap().name,
                format!("HentaiPark-0.20.4-{suffix}")
            );
        }
        for arch in ["arm64", "x64"] {
            assert_eq!(
                found
                    .package(&format!("windows-{arch}-portable"))
                    .unwrap()
                    .name,
                format!("HentaiPark-0.20.4-{arch}.zip")
            );
        }
        assert!(found.package("windows-x64-setup").is_none());
        assert!(Release::parse(&doc, "0.20.4").unwrap().is_none());
        assert!(Release::parse(&doc, "0.20.5").unwrap().is_none());
        assert!(Release::parse(&release("v0.20.0-fork.3", false), "0.20.4")
            .unwrap()
            .is_none());
        assert!(Release::parse(&release("v0.20.5", false), "0.20.4")
            .unwrap()
            .is_some());
    }

    #[test]
    fn fork_updates_match_packages_and_respect_release_order() {
        let tag = "v0.20.0-fork.10";
        let mut doc = release(tag, false);
        let asset = |suffix: &str| {
            let name = format!("HentaiPark-0.20.0-fork.10-{suffix}");
            json!({"browser_download_url":format!("{GITHUB}/download/{tag}/{name}"),
                "name":name,"size":123,"digest":format!("sha256:{}", "a".repeat(64))})
        };
        doc["assets"] = json!([
            asset("android-arm64-v8a.apk"),
            asset("windows-x64-portable-unsigned.zip")
        ]);
        let found = Release::parse(&doc, "0.20.0-fork.9").unwrap().unwrap();
        assert!(!found.downgrade && !found.prerelease);
        assert!(found.apk(&["arm64-v8a".into()]).is_some());
        assert!(found.package("windows-x64-portable").is_some());
        for current in ["0.20.0-fork.10", "0.20.0-fork.11"] {
            assert!(Release::parse(&doc, current).unwrap().is_none());
        }
        doc["assets"][0]["browser_download_url"] = json!("https://example.org/test.apk");
        doc["assets"][1]["digest"] = Value::Null;
        assert!(Release::parse(&doc, "0.20.0-fork.9")
            .unwrap()
            .unwrap()
            .assets
            .is_empty());
        doc["prerelease"] = json!(true);
        assert!(Release::parse(&doc, "0.20.0-fork.9").unwrap().is_none());
    }

    #[test]
    fn ignores_prerelease_for_stable_update_checks() {
        assert!(Release::parse(&release("v0.17.3", true), "0.15.6")
            .unwrap()
            .is_none());
    }

    #[test]
    fn reports_a_lower_stable_release_for_a_prerelease_install() {
        let found = Release::parse(&release("v0.15.6", false), "0.17.3+94")
            .unwrap()
            .expect("stable release should be reported");
        assert!(found.downgrade);
        assert_eq!(found.version, "0.15.6");
    }

    #[test]
    fn ignores_build_metadata_when_versions_match() {
        assert!(Release::parse(&release("v0.17.3", false), "0.17.3+94")
            .unwrap()
            .is_none());
    }

    #[test]
    fn parses_prerelease_candidates_for_manual_comparison() {
        let found = Release::parse_any(&release("v0.18.0-rc.1", true), "0.17.3")
            .unwrap()
            .expect("pre-release candidate");
        assert!(found.prerelease);
        assert!(!found.downgrade);
    }
}

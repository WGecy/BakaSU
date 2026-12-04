use std::io::Write as _;
use std::path::Path;

use anyhow::{Context, Result};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stage {
    Load,
    Inject,
    Failed,
    RetryOnReboot,
}

pub const CAPTURE_DELAY_SECS: u64 = 150;

pub const CAPTURE_MAX_DELAY_SECS: u64 = 900;

#[must_use]
pub fn parse_capture_delay(content: &str) -> u64 {
    content
        .lines()
        .filter_map(|line| line.split_once('='))
        .filter(|(key, _)| *key == "delay")
        .filter_map(|(_, value)| value.trim().parse::<u64>().ok())
        .next_back()
        .unwrap_or(CAPTURE_DELAY_SECS)
        .min(CAPTURE_MAX_DELAY_SECS)
}

impl Stage {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Load => "load",
            Self::Inject => "inject",
            Self::Failed => "failed",
            Self::RetryOnReboot => "retry-on-reboot",
        }
    }

    #[must_use]
    pub fn parse(value: &str) -> Option<Self> {
        match value.trim() {
            "load" => Some(Self::Load),
            "inject" => Some(Self::Inject),
            "failed" => Some(Self::Failed),
            "retry-on-reboot" => Some(Self::RetryOnReboot),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Inflight {
    pub boot_id: String,
    pub generation: u64,
    pub stage: Stage,
    pub provider: String,
    pub detail: String,
}

impl Inflight {
    pub fn blocks_provider(
        &self,
        epoch: &crate::startup_epoch::StartupEpoch,
        provider: &str,
        configured: &str,
    ) -> bool {
        if self.stage == Stage::Load || !self.is_from_earlier_cycle(epoch) {
            return false;
        }
        if self.boot_id == epoch.boot_id {
            return true;
        }
        self.stage != Stage::RetryOnReboot
            && (self.provider == provider
                || self.provider == "builtin"
                    && self
                        .detail
                        .split_whitespace()
                        .any(|part| part.strip_prefix("configured=") == Some(configured)))
    }

    fn is_from_earlier_cycle(&self, epoch: &crate::startup_epoch::StartupEpoch) -> bool {
        self.boot_id != epoch.boot_id
            || (self.generation != 0 && self.generation != epoch.generation)
    }

    #[must_use]
    pub fn describe(&self) -> String {
        let detail = if self.detail.is_empty() {
            String::new()
        } else {
            format!(" ({})", self.detail)
        };
        format!(
            "{} {}{detail} in boot {} generation {}",
            self.stage.as_str(),
            self.provider,
            self.boot_id,
            self.generation,
        )
    }
}

#[must_use]
pub fn current_boot_id() -> String {
    std::fs::read_to_string("/proc/sys/kernel/random/boot_id")
        .map_or_else(|_| String::new(), |value| value.trim().to_string())
}

pub fn begin(
    path: &Path,
    stage: Stage,
    provider: &str,
    detail: &str,
    boot_id: &str,
    generation: u64,
) -> Result<()> {
    let parent = path
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    std::fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |since| since.as_secs());
    let mut file = tempfile::NamedTempFile::new_in(parent)
        .with_context(|| format!("stage {}", path.display()))?;
    file.write_all(
        format!(
            "boot_id={boot_id}\ngeneration={generation}\nstage={}\nprovider={}\ndetail={}\ntime={stamp}\n",
            stage.as_str(),
            sanitize(provider),
            sanitize(detail),
        )
        .as_bytes(),
    )
    .with_context(|| format!("write {}", path.display()))?;
    file.as_file()
        .sync_all()
        .with_context(|| format!("sync {}", path.display()))?;
    file.persist(path)
        .with_context(|| format!("publish {}", path.display()))?;
    std::fs::File::open(parent)?
        .sync_all()
        .with_context(|| format!("sync {}", parent.display()))
}

#[must_use]
pub fn read(path: &Path) -> Option<Inflight> {
    let content = std::fs::read_to_string(path).ok()?;
    let mut boot_id = None;
    let mut generation = None;
    let mut stage = None;
    let mut provider = None;
    let mut detail = None;
    for line in content.lines() {
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        match key {
            "boot_id" => boot_id = Some(value.to_string()),
            "generation" => generation = value.parse().ok(),
            "stage" => stage = Stage::parse(value),
            "provider" => provider = Some(value.to_string()),
            "detail" => detail = Some(value.to_string()),
            _ => {}
        }
    }
    Some(Inflight {
        boot_id: boot_id?,
        generation: generation.unwrap_or(0),
        stage: stage?,
        provider: provider?,
        detail: detail.unwrap_or_default(),
    })
}

#[cfg(test)]
fn died_at(path: &Path, epoch: &crate::startup_epoch::StartupEpoch) -> bool {
    read(path).is_some_and(|record| record.is_from_earlier_cycle(epoch))
}

pub fn clear(path: &Path) {
    if let Err(error) = try_clear(path) {
        log::warn!("mount guard: {error:#}");
    }
}

pub fn try_clear(path: &Path) -> Result<()> {
    remove(path, "")
}

pub fn clear_if_ours(path: &Path) -> Result<()> {
    let epoch = crate::startup_epoch::current_or_create()?;
    clear_if_ours_at(path, &epoch)
}

pub fn clear_if_ours_at(path: &Path, epoch: &crate::startup_epoch::StartupEpoch) -> Result<()> {
    let ours = read(path).is_some_and(|record| {
        record.stage == Stage::Inject
            && record.boot_id == epoch.boot_id
            && (record.generation == 0 || record.generation == epoch.generation)
    });
    if ours {
        try_clear(path)?;
    }
    Ok(())
}

fn remove(path: &Path, note: &str) -> Result<()> {
    match std::fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => {
            Err(error).with_context(|| format!("could not clear {}{note}", path.display()))
        }
    }
}

fn sanitize(value: &str) -> String {
    value.replace(['\n', '\r'], " ")
}

pub fn append_log(path: &Path, block: &str, max_bytes: u64) -> Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
    }
    let size = std::fs::metadata(path).map_or(0, |meta| meta.len());
    if size > 0 && size.saturating_add(block.len() as u64) > max_bytes {
        let rotated = path.with_extension("old");
        let _ = std::fs::remove_file(&rotated);
        std::fs::rename(path, &rotated)
            .with_context(|| format!("rotate {} to {}", path.display(), rotated.display()))?;
    }
    let mut file = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
        .with_context(|| format!("open {}", path.display()))?;
    file.write_all(block.as_bytes())
        .with_context(|| format!("append {}", path.display()))?;
    let _ = file.sync_all();
    Ok(())
}

#[cfg(test)]
#[path = "mount_guard_tests.rs"]
mod tests;

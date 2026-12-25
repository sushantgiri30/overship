//! Shared receive path for both transports (raw TCP protocol + HTTP upload).
use anyhow::{bail, Context, Result};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use tokio::io::AsyncWriteExt;

use crate::protocol::{safe_basename, unique_path};
use crate::state;

pub struct Incoming {
    dest: PathBuf,
    tmp: PathBuf,
    file: Option<tokio::fs::File>,
    hasher: Sha256,
    written: u64,
    total: u64,
    name: String,
    sender: String,
}

impl Incoming {
    pub async fn begin(dir: &Path, raw_name: &str, total: u64, sender: &str) -> Result<Self> {
        let name = safe_basename(raw_name).with_context(|| format!("unsafe filename {raw_name:?}"))?;
        let sender_clean = sender.replace(['\n', '\r', '\0'], " ");
        let sender_clean: String = if sender_clean.trim().is_empty() {
            "unknown".into()
        } else {
            sender_clean.chars().take(64).collect()
        };
        tokio::fs::create_dir_all(dir).await.context("creating receive dir")?;
        let dest = unique_path(dir, &name);
        let tmp = dest.with_extension("overship.part");
        let file = tokio::fs::File::create(&tmp).await.context("creating temp file")?;
        state::set_transfer(&name, 0, total, &sender_clean);
        Ok(Self {
            dest,
            tmp,
            file: Some(file),
            hasher: Sha256::new(),
            written: 0,
            total,
            name,
            sender: sender_clean,
        })
    }

    pub async fn write(&mut self, data: &[u8]) -> Result<()> {
        if data.is_empty() {
            return Ok(());
        }
        if self.written + data.len() as u64 > self.total {
            bail!("sender sent more bytes than announced");
        }
        self.hasher.update(data);
        if let Some(f) = self.file.as_mut() {
            f.write_all(data).await.context("writing file")?;
        }
        self.written += data.len() as u64;
        state::set_transfer(&self.name, self.written, self.total, &self.sender);
        Ok(())
    }

    pub fn written(&self) -> u64 {
        self.written
    }
    pub fn total(&self) -> u64 {
        self.total
    }
    pub fn name(&self) -> &str {
        &self.name
    }

    /// Verify checksum if `expected` is given, flush, and move into place.
    pub async fn finish(mut self, expected: Option<[u8; 32]>) -> Result<PathBuf> {
        if self.written != self.total {
            let (got, want) = (self.written, self.total);
            self.abort().await;
            bail!("incomplete transfer: got {got} of {want} bytes");
        }
        if let Some(exp) = expected {
            let got = self.hasher.clone().finalize();
            if got.as_slice() != exp {
                self.abort().await;
                bail!("checksum mismatch");
            }
        }
        if let Some(mut f) = self.file.take() {
            f.flush().await.context("flushing file")?;
            f.sync_data().await.ok();
        }
        tokio::fs::rename(&self.tmp, &self.dest)
            .await
            .with_context(|| format!("finalising {}", self.dest.display()))?;
        state::note_received(&self.sender, &self.name, self.total, &self.dest.to_string_lossy());
        Ok(self.dest)
    }

    pub async fn abort(mut self) {
        self.file.take();
        let _ = tokio::fs::remove_file(&self.tmp).await;
        state::clear_transfer();
    }
}

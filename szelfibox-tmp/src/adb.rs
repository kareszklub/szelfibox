use std::time::Duration;

use anyhow::{Context, Result, bail};
use tokio::{process::Command, time::timeout};

#[derive(Clone, Default)]
pub struct Adb {}

impl Adb {
    async fn run(&self, args: &[&str]) -> Result<String> {
        let mut cmd = Command::new("adb");
        cmd.args(args).kill_on_drop(true);

        let out = timeout(Duration::from_secs(15), cmd.output())
            .await
            .context("adb timed out")?
            .context("could not run adb")?;

        if !out.status.success() {
            bail!(
                "`adb {}` failed: {}",
                args.join(" "),
                String::from_utf8_lossy(&out.stderr).trim()
            );
        }
        Ok(String::from_utf8_lossy(&out.stdout).trim().to_owned())
    }

    pub async fn forward(&self, port: u16) -> Result<()> {
        let spec = format!("tcp:{port}");
        self.run(&["forward", &spec, &spec]).await?;
        Ok(())
    }

    pub async fn remove_forward(&self, port: u16) -> Result<()> {
        let spec = format!("tcp:{port}");
        self.run(&["forward", "--remove", &spec]).await?;
        Ok(())
    }
}

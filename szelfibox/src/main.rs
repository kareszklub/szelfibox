use log::info;
use tokio_util::sync::CancellationToken;

use crate::photo_server::run_server;

mod adb;
mod device;
mod gui;
mod photo_server;
mod proto;

const PHONE_PORT: u16 = 7000;
const SERVER_PORT: u16 = 8000;
const PHOTOS_DIR: &str = "photos";

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    simple_logger::init_with_level(log::Level::Info)?;

    let adb = adb::Adb::default();
    let (handle, io) = device::channel();
    let token = CancellationToken::new();

    {
        let adb = adb.clone();
        let token = token.clone();
        tokio::spawn(async move {
            tokio::select! {
                _ = device::run_forever(adb, PHONE_PORT, io) => {},
                _ = tokio::signal::ctrl_c() => {
                        token.cancel();
                    },
                _ = token.cancelled() => {
                    info!("Shutting down main task...");
                }
            };
        });
    }

    tokio::spawn(run_server(SERVER_PORT, token.clone()));

    gui::run_gui(handle, token)?;

    adb.remove_forward(PHONE_PORT).await?;

    Ok(())
}

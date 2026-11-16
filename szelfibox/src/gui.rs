use std::sync::{Arc, Mutex, mpsc};
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::anyhow;
use eframe::egui::{self, ColorImage};
use log::error;
use tokio_util::sync::CancellationToken;

use crate::PHOTOS_DIR;
use crate::device::{Handle, Photo};

type FrameSlot = Arc<Mutex<Option<egui::ColorImage>>>;
const PHOTO_SERVER_URL: &str = "http://localhost:8000";

enum CaptureMsg {
    Done(Photo, u128, egui::ColorImage),
    Failed(String),
}

struct PhotoInfo {
    photo: Photo,
    timestamp: u128,
    texture: egui::TextureHandle,
}

struct MyApp {
    handle: Handle,
    token: CancellationToken,
    slot: FrameSlot,
    preview_frame: Option<egui::TextureHandle>,
    photo: Option<PhotoInfo>,
    capture_tx: mpsc::Sender<CaptureMsg>,
    capture_rx: mpsc::Receiver<CaptureMsg>,
    capturing: bool,
}

impl MyApp {
    fn new(handle: Handle, token: CancellationToken, slot: FrameSlot) -> Self {
        let (capture_tx, capture_rx) = mpsc::channel();
        Self {
            handle,
            token,
            slot,
            preview_frame: None,
            capture_tx,
            capture_rx,
            capturing: false,
            photo: None,
        }
    }
}

async fn capture_and_decode(handle: Handle) -> anyhow::Result<(Photo, u128, egui::ColorImage)> {
    let photo = handle.capture().await?;
    let jpeg = photo.jpeg.clone();
    let (timestamp, img) =
        tokio::task::spawn_blocking(move || -> anyhow::Result<(u128, ColorImage)> {
            let timestamp = save_photo(&jpeg)?;
            let img = decode(&jpeg).ok_or_else(|| anyhow!("failed to decode captured photo"))?;
            Ok((timestamp, img))
        })
        .await??;
    Ok((photo, timestamp, img))
}

fn save_photo(jpeg: &[u8]) -> anyhow::Result<u128> {
    let photos_dir = std::path::Path::new(PHOTOS_DIR);
    std::fs::create_dir_all(photos_dir)?;
    let timestamp = SystemTime::now().duration_since(UNIX_EPOCH)?.as_millis();
    let path = photos_dir.join(format!("IMG_{timestamp}.jpg"));
    std::fs::write(&path, jpeg)?;
    Ok(timestamp)
}

impl eframe::App for MyApp {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        let opts = egui::TextureOptions::LINEAR;

        if let Some(img) = self.slot.lock().unwrap().take() {
            match &mut self.preview_frame {
                Some(tex) => tex.set(img, opts),
                None => self.preview_frame = Some(ui.ctx().load_texture("preview", img, opts)),
            }
        }

        while let Ok(msg) = self.capture_rx.try_recv() {
            self.capturing = false;
            match msg {
                CaptureMsg::Done(photo, timestamp, img) => {
                    let texture = ui.ctx().load_texture("photo", img, opts);
                    self.photo = Some(PhotoInfo {
                        photo,
                        timestamp,
                        texture,
                    });
                }
                CaptureMsg::Failed(e) => error!("Capture failed: {e}"),
            }
        }

        egui::CentralPanel::default().show(ui, |ui| {
            egui::ScrollArea::vertical().show(ui, |ui| {
                match &self.preview_frame {
                    Some(tex) => {
                        ui.add(egui::Image::new(tex).max_width(ui.available_width()));
                    }
                    None => {
                        ui.label("Waiting for first frame");
                    }
                }

                ui.horizontal(|ui| {
                    let clicked = ui
                        .add_enabled(!self.capturing, egui::Button::new("Take picture"))
                        .clicked();
                    if self.capturing {
                        ui.spinner();
                    }

                    if clicked {
                        self.capturing = true;

                        let handle = self.handle.clone();
                        let tx = self.capture_tx.clone();
                        let ctx = ui.ctx().clone();
                        let token = self.token.clone();
                        tokio::spawn(async move {
                            let msg = tokio::select! {
                                _ = token.cancelled() => return,
                                r = capture_and_decode(handle) => match r {
                                    Ok((photo, timestamp, img)) => CaptureMsg::Done(photo, timestamp, img),
                                    Err(e) => CaptureMsg::Failed(e.to_string()),
                                },
                            };
                            let _ = tx.send(msg);
                            ctx.request_repaint();
                        });
                    }
                });

                if let Some(photo) = &self.photo {
                    ui.separator();
                    ui.add(egui::Image::new(&photo.texture).max_width(ui.available_width()));
                    ui.hyperlink(&format!(
                        "{}/{}",
                        std::env::var("PHOTO_SERVER_URL")
                            .unwrap_or_else(|_| PHOTO_SERVER_URL.to_owned())
                            .trim_end_matches('/'),
                        photo.timestamp
                    ));
                }
            });
        });
    }

    fn on_exit(&mut self) {
        self.token.cancel();
    }
}

fn decode(jpeg: &[u8]) -> Option<egui::ColorImage> {
    let img = image::load_from_memory_with_format(jpeg, image::ImageFormat::Jpeg)
        .ok()?
        .into_rgba8();
    let size = [img.width() as usize, img.height() as usize];
    Some(egui::ColorImage::from_rgba_unmultiplied(size, img.as_raw()))
}

pub fn run_gui(handle: Handle, token: CancellationToken) -> anyhow::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default(),
        ..Default::default()
    };
    eframe::run_native(
        "Szelfibox",
        options,
        Box::new(|cc| {
            {
                let ctx = cc.egui_ctx.clone();
                let token = token.clone();
                tokio::spawn(async move {
                    token.cancelled().await;
                    ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                });
            }

            let slot: FrameSlot = Arc::new(Mutex::new(None));
            {
                let ctx = cc.egui_ctx.clone();
                let token = token.clone();
                let slot = slot.clone();
                let mut rx = handle.preview.clone();
                tokio::spawn(async move {
                    loop {
                        tokio::select! {
                            _ = token.cancelled() => break,
                            _ = rx.changed() => {
                                let jpeg = rx
                                    .borrow_and_update()
                                    .as_ref()
                                    .map(|f| f.jpeg.clone());
                                let Some(jpeg) = jpeg else { continue };

                                let decoded =
                                    tokio::task::spawn_blocking(move || decode(&jpeg)).await;
                                if let Ok(Some(img)) = decoded {
                                    *slot.lock().unwrap() = Some(img);
                                    ctx.request_repaint();
                                }
                            }
                        }
                    }
                });
            }

            Ok(Box::new(MyApp::new(handle, token, slot)))
        }),
    )
    .map_err(|e| anyhow!(e))
}

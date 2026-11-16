use axum::{
    Router,
    extract::Path,
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::get,
};
use log::info;
use std::{net::SocketAddr, path::PathBuf};
use tokio::fs::File;
use tokio::io::AsyncReadExt;
use tokio_util::sync::CancellationToken;

use crate::PHOTOS_DIR;

pub async fn run_server(port: u16, token: CancellationToken) {
    let app = Router::new().route("/:name", get(serve_jpg));

    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    info!("Axum server running at http://{}", addr);

    axum::Server::bind(&addr)
        .serve(app.into_make_service())
        .with_graceful_shutdown(async move { token.cancelled().await })
        .await
        .unwrap();
}

async fn serve_jpg(Path(name): Path<String>) -> Response {
    let mut path = PathBuf::from(PHOTOS_DIR);
    let filename = format!("IMG_{}.jpg", name);
    path.push(&filename);

    if !path.exists() {
        return StatusCode::NOT_FOUND.into_response();
    }

    match File::open(&path).await {
        Ok(mut file) => {
            let mut buf = Vec::new();
            if file.read_to_end(&mut buf).await.is_err() {
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            }
            (
                [
                    ("Content-Type", "image/jpeg"),
                    (
                        "Content-Disposition",
                        &format!("attachment; filename=\"{}\"", filename),
                    ),
                ],
                buf,
            )
                .into_response()
        }
        Err(_) => StatusCode::NOT_FOUND.into_response(),
    }
}

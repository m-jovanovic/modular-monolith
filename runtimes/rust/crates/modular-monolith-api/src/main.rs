use std::net::SocketAddr;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    let config = modular_monolith_api::AppConfig::from_env()?;
    let port = config.port;
    let app = modular_monolith_api::build_app(config).await?;

    let bind_addr = SocketAddr::from(([0, 0, 0, 0], port));
    tracing::info!("Rust Modular Monolith listening on http://{bind_addr}");
    let listener = tokio::net::TcpListener::bind(bind_addr).await?;
    axum::serve(listener, app.router.clone()).await?;
    Ok(())
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    if let Err(err) = livebridge::run(args).await {
        eprintln!("LiveBridge 启动失败: {}", err);
        std::process::exit(1);
    }
}

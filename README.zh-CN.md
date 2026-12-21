# LiveBridge

**简体中文** | [English](README.md)

[![Rust](https://img.shields.io/badge/Rust-2021-orange?logo=rust&logoColor=white)](https://www.rust-lang.org) [![Tokio](https://img.shields.io/badge/Tokio-1.x-blue)](https://tokio.rs) [![Axum](https://img.shields.io/badge/Axum-0.8-6DB33F)](https://github.com/tokio-rs/axum)

单进程本地直播服务器。RTMP / WebSocket 推流进来，浏览器和局域网电视就能看。

- 一个二进制，一条命令，不需要数据库、Nginx、ffmpeg，也不转码
- HTTP-FLV 延迟 1~3 秒，HLS 兜底兼容 Safari 与老设备
- 自带管理控制台、播放页、投屏台，以及把浏览器标签页推成直播的 Chrome / Edge 扩展
- 房间、流与 HLS 切片全在内存中，重启即清空

## 快速上手

需要 Rust 工具链（stable）。

```bash
cargo build --release
./target/release/livebridge
```

建一个直播间，拿到推流密钥：

```bash
curl -X POST localhost:8080/api/rooms -H 'Content-Type: application/json' -d '{"name":"demo"}'
```

推一段测试画面（`KEY` 换成上一步返回的 `streamKey`）：

```bash
ffmpeg -re -f lavfi -i testsrc2=size=1280x720:rate=30 \
  -f lavfi -i sine=frequency=440:sample_rate=44100 \
  -c:v libx264 -preset veryfast -tune zerolatency -g 60 -pix_fmt yuv420p \
  -c:a aac -f flv rtmp://localhost:1935/live/KEY
```

打开 `http://localhost:8080/player.html?key=KEY` 看画面。控制台在 `/console.html`，投屏台在 `/cast.html`。
OBS 推流地址填 `rtmp://localhost:1935/live`，串流密钥填 `KEY`，视频选 H.264，音频选 AAC。

浏览器扩展在 `extension/` 目录，免构建，直接用 Chrome / Edge 的「加载已解压的扩展程序」加载即可。

## 性能对比

同一台机器（Apple M5 Pro / 24 GB / macOS）上的本机回环基准：1080p30 约 8 Mbps RTMP 推流，
对比 Rust 版与 Java 存档版。

![启动时间、空闲内存与包体积](assets/perf/startup_memory.png)

![HTTP 与 HLS 吞吐](assets/perf/http_hls.png)

![直播负载下的 CPU 与内存](assets/perf/streaming.png)

Rust 版启动快约 200 倍，内存占用低 7~29 倍，轻量 HTTP / HLS 接口吞吐高约 1.5~5 倍，推流与分发 CPU 低 15%~60%；
300 路并发 FLV 分发时两者吞吐基本一致（约 2.45 Gbps），Rust 版 CPU 与内存余量更大。

## 版本说明

当前 `main` 分支是 Rust 版本；Java 版本已归档，可用 `git checkout java-version` 查看。

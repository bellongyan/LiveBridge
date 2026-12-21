# LiveBridge

**English** | [简体中文](README.zh-CN.md)

[![Rust](https://img.shields.io/badge/Rust-2021-orange?logo=rust&logoColor=white)](https://www.rust-lang.org) [![Tokio](https://img.shields.io/badge/Tokio-1.x-blue)](https://tokio.rs) [![Axum](https://img.shields.io/badge/Axum-0.8-6DB33F)](https://github.com/tokio-rs/axum)

A single-process local live streaming server. Push via RTMP or WebSocket, and watch in a browser or on a TV in your LAN.

- One binary, one command. No database, Nginx, or ffmpeg needed on the server, and no transcoding.
- HTTP-FLV with 1–3 seconds of latency; HLS fallback for Safari and older devices.
- Built-in console, player, casting page, and a Chrome / Edge extension that turns a browser tab into a live stream.
- Rooms, streams, and HLS segments live in memory and are cleared on restart.

## Quick Start

Requires the Rust toolchain (stable).

```bash
cargo build --release
./target/release/livebridge
```

Create a room to get a stream key:

```bash
curl -X POST localhost:8080/api/rooms -H 'Content-Type: application/json' -d '{"name":"demo"}'
```

Push a test stream (replace `KEY` with the returned `streamKey`):

```bash
ffmpeg -re -f lavfi -i testsrc2=size=1280x720:rate=30 \
  -f lavfi -i sine=frequency=440:sample_rate=44100 \
  -c:v libx264 -preset veryfast -tune zerolatency -g 60 -pix_fmt yuv420p \
  -c:a aac -f flv rtmp://localhost:1935/live/KEY
```

Open `http://localhost:8080/player.html?key=KEY` to watch. The console is at `/console.html`, and the casting page is at `/cast.html`.
For OBS, use `rtmp://localhost:1935/live` as the server and `KEY` as the stream key, with H.264 video and AAC audio.

The browser extension is in `extension/` and needs no build step. Load it in Chrome / Edge via "Load unpacked".

## Performance

Loopback benchmarks on the same machine (Apple M5 Pro / 24 GB / macOS), comparing the Rust build with the archived Java build, using a 1080p30 RTMP stream at ~8 Mbps.

![Startup time, idle memory, and artifact size](assets/perf/startup_memory.png)

![HTTP and HLS throughput](assets/perf/http_hls.png)

![CPU and memory under streaming load](assets/perf/streaming.png)

The Rust build starts ~200× faster, uses 7–29× less memory, serves lightweight HTTP / HLS endpoints ~1.5–5× faster, and uses 15–60% less CPU for ingest and fan-out. Both deliver the same throughput at 300 concurrent FLV viewers (~2.45 Gbps), while Rust leaves more CPU and memory headroom.

## Versions

The `main` branch is the Rust version. The Java version is archived under the `java-version` tag (`git checkout java-version`).

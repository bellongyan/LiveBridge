## LiveBridge v1.0.0

单进程本地直播服务器，一个二进制启动即可使用。

### 本版本功能

- **推流接入**：支持 RTMP（OBS / ffmpeg 等）与 WebSocket 推流
- **低延迟播放**：HTTP-FLV 延迟约 1~3 秒，HLS 兜底兼容 Safari 与老设备
- **标签页直播扩展**：Chrome / Edge 扩展可将当前标签页推成直播，支持 AAC-LC 音频与多标签页同时直播
- **房间管理**：内置控制台，支持创建、改名、更换推流密钥、删除房间，自动创建的空闲房间自动回收
- **播放与投屏**：内置播放页与投屏台，支持局域网 DLNA / UPnP 设备发现与投屏
- **投屏自动恢复**：电视断线重连后自动重新下发投屏指令
- **轻量部署**：不需要数据库、Nginx、ffmpeg，服务端不转码，所有状态保存在内存中
- **Rust 实现**：相比 Java 版启动快约 200 倍，内存占用低 7~29 倍，HTTP / HLS 接口吞吐更高

### 下载

| 平台 | 文件 |
| --- | --- |
| Windows x86（32 位） | `livebridge-windows-x86.zip` |
| Windows x64 | `livebridge-windows-x64.zip` |
| Windows ARM64 | `livebridge-windows-arm64.zip` |
| macOS Apple Silicon | `livebridge-macos-arm64.tar.gz` |

解压后直接运行 `livebridge.exe` 或 `livebridge`，默认监听 HTTP `8080` 与 RTMP `1935` 端口。

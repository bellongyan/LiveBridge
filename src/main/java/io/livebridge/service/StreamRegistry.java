package io.livebridge.service;

import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.stream.LiveStream;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 直播流注册表：{@code stream_key -> LiveStream}，进程内唯一，不持久化。
 *
 * <p>房间（Room）与流（LiveStream）是两个概念：
 * 房间是业务对象（可创建、可删除），流是媒体状态载体。推流上线时按需创建流对象，
 * 推流断开后流对象保留（用于统计与状态展示），房间被删除时才真正回收。
 */
@Service
public class StreamRegistry {

    private final Map<String, LiveStream> streams = new ConcurrentHashMap<>();
    private final LiveBridgeProperties properties;

    public StreamRegistry(LiveBridgeProperties properties) {
        this.properties = properties;
    }

    /** 获取流对象，不存在则创建（推流接入时调用）。 */
    public LiveStream getOrCreate(String streamKey) {
        return streams.computeIfAbsent(streamKey, key -> new LiveStream(key, properties));
    }

    public Optional<LiveStream> find(String streamKey) {
        return Optional.ofNullable(streams.get(streamKey));
    }

    /** 移除流：先踢掉推流连接，再收尾切片与会话。 */
    public void remove(String streamKey) {
        LiveStream stream = streams.remove(streamKey);
        if (stream != null) {
            stream.kickPublisher();
            stream.stopPublish();
        }
    }

    public Collection<LiveStream> all() {
        return List.copyOf(streams.values());
    }

    /** 当前正在推流的流数量。 */
    public long publishingCount() {
        return streams.values().stream().filter(LiveStream::isPublishing).count();
    }

    public int size() {
        return streams.size();
    }
}

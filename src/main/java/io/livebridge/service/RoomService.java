package io.livebridge.service;

import io.livebridge.api.error.ApiException;
import io.livebridge.domain.Room;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

/**
 * 房间管理（纯内存，进程退出即清空）。
 *
 * <p>同时维护两张索引：{@code roomId -> Room} 与 {@code streamKey -> Room}，
 * 后者供 RTMP 接入层校验推流密钥。
 *
 * <p><b>并发</b>：四个写操作（{@code create} / {@code update} / {@code delete} /
 * {@code ensureRoomForStream}）统一用对象锁串行化。本地工具并发量极低，一把粗锁足够，
 * 换来的是「两张索引永远一致」这条不变量——不需要再考虑中间态。读操作走 {@link ConcurrentHashMap}，不加锁。
 */
@Service
public class RoomService {

    private static final Logger log = LoggerFactory.getLogger(RoomService.class);

    private static final Pattern STREAM_KEY_PATTERN = Pattern.compile("[A-Za-z0-9_-]{4,64}");
    private static final String KEY_ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int KEY_LENGTH = 16;

    private final ConcurrentMap<String, Room> roomsById = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Room> roomsByStreamKey = new ConcurrentHashMap<>();
    private final StreamRegistry streamRegistry;
    private final SecureRandom random = new SecureRandom();

    public RoomService(StreamRegistry streamRegistry) {
        this.streamRegistry = streamRegistry;
    }

    /**
     * 创建直播间。
     *
     * <p>{@code synchronized}：{@code containsKey} 与 {@code put} 必须原子，
     * 否则两个并发请求用同一 stream_key 会双双通过检查，后写覆盖先写，
     * 结果 {@code roomsById} 里两个房间共用一个 key。
     *
     * @param name              房间名称，可为空（自动生成）
     * @param requestedStreamKey 指定推流密钥，为空则随机生成
     */
    public synchronized Room create(String name, String requestedStreamKey) {
        String streamKey;
        if (requestedStreamKey == null || requestedStreamKey.isBlank()) {
            streamKey = generateStreamKey();
        } else {
            streamKey = requestedStreamKey.trim();
            if (!STREAM_KEY_PATTERN.matcher(streamKey).matches()) {
                throw ApiException.badRequest("INVALID_STREAM_KEY",
                        "stream_key 只能包含字母、数字、下划线和连字符，长度 4~64");
            }
            if (roomsByStreamKey.containsKey(streamKey)) {
                throw ApiException.conflict("STREAM_KEY_EXISTS", "stream_key 已被占用：" + streamKey);
            }
        }

        String roomName = (name == null || name.isBlank()) ? "直播间-" + streamKey.substring(0, 6) : name.trim();
        if (roomName.length() > 64) {
            roomName = roomName.substring(0, 64);
        }
        Room room = new Room(newRoomId(), roomName, streamKey, Instant.now(), false);
        roomsById.put(room.roomId(), room);
        roomsByStreamKey.put(room.streamKey(), room);
        log.info("【房间】创建成功 roomId={} name={} streamKey={}", room.roomId(), room.name(), room.streamKey());
        return room;
    }

    /**
     * 推流端带着未注册的 stream_key 推流时自动建房（受配置开关控制）。
     *
     * <p>与 {@link #create} 共用同一把锁：否则「检查 key 不存在 → 插入」与手工建房的
     * 同名插入之间存在窗口，两张索引会短暂/长期不一致。
     *
     * <p>同样要过 {@link #STREAM_KEY_PATTERN} 校验：这条路径的 key 完全来自 RTMP/WS 对端，
     * 不校验的话任意长度、任意字符的 key 都会进 URL、进房间名、进日志。
     *
     * @throws ApiException {@code INVALID_STREAM_KEY} key 不合法
     */
    public synchronized Room ensureRoomForStream(String streamKey) {
        if (streamKey == null || !STREAM_KEY_PATTERN.matcher(streamKey).matches()) {
            throw ApiException.badRequest("INVALID_STREAM_KEY",
                    "stream_key 只能包含字母、数字、下划线和连字符，长度 4~64");
        }
        Room existing = roomsByStreamKey.get(streamKey);
        if (existing != null) {
            return existing;
        }
        String roomName = "auto-" + streamKey;
        if (roomName.length() > 64) {
            roomName = roomName.substring(0, 64);
        }
        Room created = new Room(newRoomId(), roomName, streamKey, Instant.now(), true);
        roomsById.put(created.roomId(), created);
        roomsByStreamKey.put(streamKey, created);
        log.info("【房间】推流端自动创建 roomId={} streamKey={}", created.roomId(), streamKey);
        return created;
    }

    public Optional<Room> findById(String roomId) {
        return Optional.ofNullable(roomsById.get(roomId));
    }

    public Optional<Room> findByStreamKey(String streamKey) {
        return Optional.ofNullable(roomsByStreamKey.get(streamKey));
    }

    public List<Room> list() {
        return roomsById.values().stream()
                .sorted(Comparator.comparing(Room::createdAt))
                .toList();
    }

    /**
     * 修改直播间：改名称，和/或改推流密钥。
     *
     * <p>改 stream_key 只在房间离线时允许——正在推流时换 key 会让 RTMP 会话、
     * 播放地址、投屏连线全部对不上，属于必然踩坑的操作，直接拒绝。
     * 两张索引一起改，避免出现「按 id 能查到、按 key 查不到」的中间态。
     *
     * @param roomId             房间 ID
     * @param name               新名称，null 或空白表示不改
     * @param requestedStreamKey 新推流密钥，null 或空白表示不改
     */
    public synchronized Room update(String roomId, String name, String requestedStreamKey) {
        Room current = roomsById.get(roomId);
        if (current == null) {
            throw ApiException.notFound("ROOM_NOT_FOUND", "房间不存在：" + roomId);
        }

        String newName = current.name();
        if (name != null && !name.isBlank()) {
            newName = name.trim();
            if (newName.length() > 64) {
                newName = newName.substring(0, 64);
            }
        }

        String newKey = current.streamKey();
        boolean keyChanged = requestedStreamKey != null && !requestedStreamKey.isBlank()
                && !requestedStreamKey.trim().equals(current.streamKey());
        if (keyChanged) {
            String candidate = requestedStreamKey.trim();
            if (!STREAM_KEY_PATTERN.matcher(candidate).matches()) {
                throw ApiException.badRequest("INVALID_STREAM_KEY",
                        "stream_key 只能包含字母、数字、下划线和连字符，长度 4~64");
            }
            if (roomsByStreamKey.containsKey(candidate)) {
                throw ApiException.conflict("STREAM_KEY_EXISTS", "stream_key 已被占用：" + candidate);
            }
            boolean publishing = streamRegistry.find(current.streamKey())
                    .map(io.livebridge.stream.LiveStream::isPublishing)
                    .orElse(false);
            if (publishing) {
                throw ApiException.conflict("ROOM_LIVE",
                        "房间正在直播，停止推流后才能修改 stream_key");
            }
            newKey = candidate;
        }

        if (newName.equals(current.name()) && newKey.equals(current.streamKey())) {
            return current;
        }

        Room updated = new Room(current.roomId(), newName, newKey, current.createdAt(), current.autoCreated());
        roomsById.put(updated.roomId(), updated);
        if (keyChanged) {
            // 先摘旧的 key 索引，再挂新索引；离线房间的流对象一并回收
            roomsByStreamKey.remove(current.streamKey(), current);
            streamRegistry.remove(current.streamKey());
            roomsByStreamKey.put(newKey, updated);
        } else {
            roomsByStreamKey.put(newKey, updated);
        }
        log.info("【房间】已修改 roomId={} name={} streamKey={}->{}", roomId, newName,
                current.streamKey(), newKey);
        return updated;
    }

    /**
     * 删除房间：踢掉推流、收尾切片、清空索引。
     *
     * <p>必须与 {@code update} 互斥：否则 update 读到 current 后 delete 先删完，
     * update 再把 roomsById.put(...) 写回去，房间"复活"、key 索引重新挂上，成为幽灵房间。
     */
    public synchronized void delete(String roomId) {
        Room room = roomsById.remove(roomId);
        if (room == null) {
            throw ApiException.notFound("ROOM_NOT_FOUND", "房间不存在：" + roomId);
        }
        roomsByStreamKey.remove(room.streamKey());
        streamRegistry.remove(room.streamKey());
        log.info("【房间】已删除 roomId={} streamKey={}", room.roomId(), room.streamKey());
    }

    public int size() {
        return roomsById.size();
    }

    private String newRoomId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private String generateStreamKey() {
        StringBuilder sb = new StringBuilder(KEY_LENGTH);
        for (int i = 0; i < KEY_LENGTH; i++) {
            sb.append(KEY_ALPHABET.charAt(random.nextInt(KEY_ALPHABET.length())));
        }
        return sb.toString();
    }
}

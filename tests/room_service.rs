use livebridge::domain::Room;
use livebridge::error::ApiError;
use livebridge::service::reaper::sweep;
use livebridge::service::{RoomService, StreamRegistry};
use livebridge::stream::StreamLimits;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Barrier};
use std::thread;
use tokio_util::sync::CancellationToken;

fn new_service() -> RoomService {
    RoomService::new(Arc::new(StreamRegistry::new(StreamLimits::default())))
}

fn code_of<T>(result: Result<T, ApiError>) -> String {
    result.err().expect("expected ApiError").code
}

#[test]
fn rename_keeps_key_and_created_at() {
    let service = new_service();
    let created = service.create(Some("旧名字"), Some("renamekey")).unwrap();
    let updated = service
        .update(&created.room_id, Some("新名字"), None)
        .unwrap();

    assert_eq!(updated.name, "新名字");
    assert_eq!(updated.stream_key, "renamekey");
    assert_eq!(updated.created_at, created.created_at);
    let found = service.find_by_id(&created.room_id).unwrap();
    assert_eq!(found, updated);
}

#[test]
fn change_key_updates_both_indices() {
    let service = new_service();
    let created = service.create(Some("房间"), Some("oldkey01")).unwrap();
    let updated = service
        .update(&created.room_id, None, Some("newkey01"))
        .unwrap();

    assert_eq!(updated.stream_key, "newkey01");
    assert!(service.find_by_stream_key("oldkey01").is_none());
    let by_key = service.find_by_stream_key("newkey01").unwrap();
    assert_eq!(by_key.room_id, created.room_id);
}

#[test]
fn taken_key_conflicts_without_mutation() {
    let service = new_service();
    service.create(Some("甲"), Some("taken001")).unwrap();
    let second = service.create(Some("乙"), Some("other001")).unwrap();

    let err = service
        .update(&second.room_id, None, Some("taken001"))
        .unwrap_err();
    assert_eq!(err.code, "STREAM_KEY_EXISTS");
    assert_eq!(
        service.find_by_id(&second.room_id).unwrap().stream_key,
        "other001"
    );
}

#[test]
fn invalid_key_is_rejected() {
    let service = new_service();
    let room = service.create(Some("房间"), Some("valid001")).unwrap();
    let err = service
        .update(&room.room_id, None, Some("a b!"))
        .unwrap_err();
    assert_eq!(err.code, "INVALID_STREAM_KEY");
}

#[test]
fn update_missing_room_returns_404() {
    let service = new_service();
    let err = service.update("nosuchid", Some("名字"), None).unwrap_err();
    assert_eq!(err.code, "ROOM_NOT_FOUND");
    assert_eq!(err.status.as_u16(), 404);
}

#[test]
fn blank_parameters_mean_no_change() {
    let service = new_service();
    let created = service.create(Some("原样"), Some("samekey01")).unwrap();
    let same = service
        .update(&created.room_id, Some("   "), Some("  "))
        .unwrap();
    assert_eq!(same, created);
}

#[test]
fn oversized_name_is_truncated_to_64_chars() {
    let service = new_service();
    let created = service.create(Some("短"), Some("longname01")).unwrap();
    let long_name = "长".repeat(80);
    let updated = service
        .update(&created.room_id, Some(&long_name), None)
        .unwrap();
    assert_eq!(updated.name.chars().count(), 64);
}

#[test]
fn auto_create_rejects_short_key() {
    let service = new_service();
    let err = service.ensure_room_for_stream("ab").unwrap_err();
    assert_eq!(err.code, "INVALID_STREAM_KEY");
    assert_eq!(service.size(), 0);
}

#[test]
fn auto_create_rejects_bad_characters_and_long_keys() {
    let service = new_service();
    assert_eq!(
        code_of(service.ensure_room_for_stream("a b!")),
        "INVALID_STREAM_KEY"
    );
    assert_eq!(
        code_of(service.ensure_room_for_stream(&"a".repeat(65))),
        "INVALID_STREAM_KEY"
    );
    assert_eq!(service.size(), 0);
}

#[test]
fn auto_create_truncates_name_and_reuses_room() {
    let service = new_service();
    let key = "k".repeat(64);
    let auto = service.ensure_room_for_stream(&key).unwrap();
    assert_eq!(auto.name.chars().count(), 64);
    assert!(auto.auto_created);
    let again = service.ensure_room_for_stream(&key).unwrap();
    assert_eq!(again, auto);
    assert_eq!(service.size(), 1);
}

// ----------------------------------------------------------------------
// 并发一致性
// ----------------------------------------------------------------------

#[test]
fn concurrent_create_with_same_key_only_one_succeeds() {
    let service = Arc::new(new_service());
    let threads = 8;
    let barrier = Arc::new(Barrier::new(threads));
    let created = Arc::new(AtomicUsize::new(0));
    let conflicted = Arc::new(AtomicUsize::new(0));
    let mut handles = Vec::new();
    for _ in 0..threads {
        let service = service.clone();
        let barrier = barrier.clone();
        let created = created.clone();
        let conflicted = conflicted.clone();
        handles.push(thread::spawn(move || {
            barrier.wait();
            match service.create(Some("并发房"), Some("samekey01")) {
                Ok(_) => {
                    created.fetch_add(1, Ordering::SeqCst);
                }
                Err(err) if err.code == "STREAM_KEY_EXISTS" => {
                    conflicted.fetch_add(1, Ordering::SeqCst);
                }
                Err(err) => panic!("unexpected error: {}", err.code),
            }
        }));
    }
    for handle in handles {
        handle.join().unwrap();
    }
    assert_eq!(created.load(Ordering::SeqCst), 1);
    assert_eq!(conflicted.load(Ordering::SeqCst), threads - 1);
    assert_eq!(service.size(), 1);
}

#[test]
fn concurrent_update_and_delete_leave_no_ghost_room() {
    let service = Arc::new(new_service());
    for i in 0..120 {
        let key = format!("race{}k", i);
        let room = service.create(Some("待删房"), Some(&key)).unwrap();
        let barrier = Arc::new(Barrier::new(2));
        let updater = {
            let service = service.clone();
            let barrier = barrier.clone();
            let room_id = room.room_id.clone();
            thread::spawn(move || {
                barrier.wait();
                match service.update(&room_id, Some("改名了"), None) {
                    Ok(_) => {}
                    Err(err) => assert_eq!(err.code, "ROOM_NOT_FOUND"),
                }
            })
        };
        let deleter = {
            let service = service.clone();
            let barrier = barrier.clone();
            let room_id = room.room_id.clone();
            thread::spawn(move || {
                barrier.wait();
                match service.delete(&room_id) {
                    Ok(()) => {}
                    Err(err) => assert_eq!(err.code, "ROOM_NOT_FOUND"),
                }
            })
        };
        updater.join().unwrap();
        deleter.join().unwrap();
        assert!(service.find_by_id(&room.room_id).is_none());
        assert!(service.find_by_stream_key(&key).is_none());
        assert_eq!(service.size(), 0);
    }
}

#[test]
fn concurrent_manual_and_auto_create_produce_one_room() {
    let service = Arc::new(new_service());
    let key = "mixedkey1";
    let barrier = Arc::new(Barrier::new(2));
    let manual = {
        let service = service.clone();
        let barrier = barrier.clone();
        let key = key.to_string();
        thread::spawn(move || {
            barrier.wait();
            let _ = service.create(Some("手工房"), Some(&key));
        })
    };
    let auto = {
        let service = service.clone();
        let barrier = barrier.clone();
        let key = key.to_string();
        thread::spawn(move || {
            barrier.wait();
            let _ = service.ensure_room_for_stream(&key);
        })
    };
    manual.join().unwrap();
    auto.join().unwrap();
    assert_eq!(service.size(), 1);
    let by_key = service.find_by_stream_key(key).unwrap();
    assert_eq!(
        by_key.room_id,
        service.find_by_id(&by_key.room_id).unwrap().room_id
    );
}

// ----------------------------------------------------------------------
// 空闲房间回收
// ----------------------------------------------------------------------

const IDLE_MS: i64 = 10_000;

fn fixture() -> (Arc<RoomService>, Arc<StreamRegistry>) {
    let registry = Arc::new(StreamRegistry::new(StreamLimits::default()));
    let rooms = Arc::new(RoomService::new(registry.clone()));
    (rooms, registry)
}

#[test]
fn auto_room_is_reaped_after_idle_timeout() {
    let (rooms, registry) = fixture();
    let auto = rooms.ensure_room_for_stream("autokey1").unwrap();
    registry.get_or_create("autokey1");
    assert!(auto.auto_created);

    let now = auto.created_at.timestamp_millis();
    assert_eq!(sweep(&rooms, &registry, IDLE_MS, now + IDLE_MS - 1), 0);
    assert_eq!(rooms.size(), 1);

    assert_eq!(sweep(&rooms, &registry, IDLE_MS, now + IDLE_MS + 1), 1);
    assert_eq!(rooms.size(), 0);
    assert!(registry.find("autokey1").is_none());
}

#[test]
fn live_auto_room_is_not_reaped() {
    let (rooms, registry) = fixture();
    rooms.ensure_room_for_stream("livekey1").unwrap();
    let stream = registry.get_or_create("livekey1");
    assert!(stream.start_publish(CancellationToken::new()));

    assert_eq!(sweep(&rooms, &registry, IDLE_MS, i64::MAX), 0);
    assert_eq!(rooms.size(), 1);

    stream.stop_publish();
    assert_eq!(sweep(&rooms, &registry, IDLE_MS, i64::MAX), 1);
    assert_eq!(rooms.size(), 0);
}

#[test]
fn manual_room_is_never_reaped() {
    let (rooms, registry) = fixture();
    let manual: Room = rooms.create(Some("我的直播间"), Some("manual01")).unwrap();
    assert_eq!(sweep(&rooms, &registry, IDLE_MS, i64::MAX), 0);
    assert!(rooms.find_by_id(&manual.room_id).is_some());
}

#[test]
fn idle_is_counted_from_stream_end_time() {
    let (rooms, registry) = fixture();
    let auto = rooms.ensure_room_for_stream("endkey01").unwrap();
    let created_at = auto.created_at.timestamp_millis();

    let stream = registry.get_or_create("endkey01");
    stream.start_publish(CancellationToken::new());
    stream.stop_publish();
    let ended_at = stream.publish_ended_at();
    assert!(ended_at >= created_at);

    assert_eq!(sweep(&rooms, &registry, IDLE_MS, ended_at + IDLE_MS - 1), 0);
    assert_eq!(sweep(&rooms, &registry, IDLE_MS, ended_at + IDLE_MS + 1), 1);
}

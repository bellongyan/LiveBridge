use livebridge::rtmp::amf::{self, AmfValue, TYPE_LONG_STRING};

fn object_lookup<'a>(value: &'a AmfValue, key: &str) -> Option<&'a AmfValue> {
    value.get(key)
}

#[test]
fn command_roundtrip() {
    let command_object = amf::object(vec![
        ("app", AmfValue::String("live".to_string())),
        (
            "tcUrl",
            AmfValue::String("rtmp://localhost:1935/live".to_string()),
        ),
        ("fpad", AmfValue::Boolean(false)),
    ]);

    let encoded = amf::encode(&[
        AmfValue::String("connect".to_string()),
        AmfValue::Number(1.0),
        command_object,
    ]);
    let values = amf::decode(&encoded).unwrap();

    assert_eq!(values.len(), 3);
    assert_eq!(values[0].as_str(), Some("connect"));
    assert_eq!(values[1].as_f64(), Some(1.0));
    assert_eq!(
        object_lookup(&values[2], "app").and_then(|v| v.as_str()),
        Some("live")
    );
    assert_eq!(
        object_lookup(&values[2], "fpad"),
        Some(&AmfValue::Boolean(false))
    );
}

#[test]
fn nested_arrays_and_null_roundtrip() {
    let metadata = amf::object(vec![
        ("width", AmfValue::Number(1280.0)),
        ("stereo", AmfValue::Boolean(true)),
        (
            "codes",
            AmfValue::StrictArray(vec![
                AmfValue::String("h264".to_string()),
                AmfValue::String("aac".to_string()),
            ]),
        ),
    ]);

    let encoded = amf::encode(&[
        AmfValue::String("onMetaData".to_string()),
        metadata,
        AmfValue::Null,
    ]);
    let values = amf::decode(&encoded).unwrap();

    let map = &values[1];
    assert_eq!(
        object_lookup(map, "width").and_then(|v| v.as_f64()),
        Some(1280.0)
    );
    assert_eq!(object_lookup(map, "stereo"), Some(&AmfValue::Boolean(true)));
    assert_eq!(
        object_lookup(map, "codes"),
        Some(&AmfValue::StrictArray(vec![
            AmfValue::String("h264".to_string()),
            AmfValue::String("aac".to_string()),
        ]))
    );
    assert_eq!(values[2], AmfValue::Null);
}

#[test]
fn long_string_uses_long_string_type() {
    let long_text = "x".repeat(70_000);
    let encoded = amf::encode(&[AmfValue::String(long_text.clone())]);
    assert_eq!(encoded[0], TYPE_LONG_STRING);
    let decoded = amf::decode(&encoded).unwrap();
    assert_eq!(decoded[0].as_str(), Some(long_text.as_str()));
}

#[test]
fn empty_object_encodes_and_decodes() {
    let encoded = amf::encode(&[AmfValue::Object(Vec::new())]);
    let decoded = amf::decode(&encoded).unwrap();
    assert!(decoded.is_empty() || matches!(decoded[0], AmfValue::Object(_)));
}

#[test]
fn oversized_strict_array_is_rejected_without_preallocation() {
    let malicious = [0x0A, 0x7F, 0xFF, 0xFF, 0xFF];
    let err = amf::decode(&malicious).unwrap_err();
    assert!(
        err.contains("Strict Array"),
        "错误信息应包含 Strict Array: {}",
        err
    );
}

#[test]
fn negative_strict_array_count_is_rejected() {
    let malicious = [0x0A, 0xFF, 0xFF, 0xFF, 0xFF];
    assert!(amf::decode(&malicious).is_err());
}

#[test]
fn legal_strict_array_decodes() {
    let encoded = amf::encode(&[AmfValue::StrictArray(vec![
        AmfValue::Number(1.0),
        AmfValue::Number(2.0),
        AmfValue::Number(3.0),
    ])]);
    let values = amf::decode(&encoded).unwrap();
    assert_eq!(
        values[0],
        AmfValue::StrictArray(vec![
            AmfValue::Number(1.0),
            AmfValue::Number(2.0),
            AmfValue::Number(3.0)
        ])
    );
}

#[test]
fn count_larger_than_actual_elements_is_truncated() {
    let data = [
        0x0A,
        0x00,
        0x00,
        0x00,
        0x05,
        amf::TYPE_NUMBER,
        0x3F,
        0xF0,
        0x00,
        0x00,
        0x00,
        0x00,
        0x00,
        0x00,
    ];
    let values = amf::decode(&data).unwrap();
    match &values[0] {
        AmfValue::StrictArray(list) => assert!(list.len() <= 1),
        other => panic!("expected StrictArray, got {:?}", other),
    }
}

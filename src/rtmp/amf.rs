//! 极简 AMF0 编解码器，只覆盖 RTMP 命令交互需要的子集。
//! 支持 Number / Boolean / String / Object / Null / Undefined / ECMA Array / Strict Array / Long String。

pub const TYPE_NUMBER: u8 = 0x00;
pub const TYPE_BOOLEAN: u8 = 0x01;
pub const TYPE_STRING: u8 = 0x02;
pub const TYPE_OBJECT: u8 = 0x03;
pub const TYPE_NULL: u8 = 0x05;
pub const TYPE_UNDEFINED: u8 = 0x06;
pub const TYPE_REFERENCE: u8 = 0x07;
pub const TYPE_ECMA_ARRAY: u8 = 0x08;
pub const TYPE_OBJECT_END: u8 = 0x09;
pub const TYPE_STRICT_ARRAY: u8 = 0x0A;
pub const TYPE_DATE: u8 = 0x0B;
pub const TYPE_LONG_STRING: u8 = 0x0C;

const MAX_STRICT_ARRAY: i32 = 1024;

#[derive(Debug, Clone, PartialEq)]
pub enum AmfValue {
    Null,
    Boolean(bool),
    Number(f64),
    String(String),
    Object(Vec<(String, AmfValue)>),
    StrictArray(Vec<AmfValue>),
}

impl AmfValue {
    pub fn get(&self, key: &str) -> Option<&AmfValue> {
        match self {
            AmfValue::Object(entries) => entries.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        match self {
            AmfValue::String(s) => Some(s),
            _ => None,
        }
    }

    pub fn as_f64(&self) -> Option<f64> {
        match self {
            AmfValue::Number(n) => Some(*n),
            _ => None,
        }
    }
}

pub fn object(entries: Vec<(&str, AmfValue)>) -> AmfValue {
    AmfValue::Object(
        entries
            .into_iter()
            .map(|(k, v)| (k.to_string(), v))
            .collect(),
    )
}

fn object_set(entries: &mut Vec<(String, AmfValue)>, key: String, value: AmfValue) {
    if let Some(entry) = entries.iter_mut().find(|(k, _)| *k == key) {
        entry.1 = value;
    } else {
        entries.push((key, value));
    }
}

/// 解码一段连续的 AMF0 值。
pub fn decode(data: &[u8]) -> Result<Vec<AmfValue>, String> {
    let mut reader = Reader {
        data,
        pos: 0,
        limit: data.len(),
    };
    let mut values = Vec::with_capacity(4);
    while reader.has_remaining() {
        values.push(reader.read_value()?);
    }
    Ok(values)
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
    limit: usize,
}

impl<'a> Reader<'a> {
    fn has_remaining(&self) -> bool {
        self.pos < self.limit
    }

    fn read_number(&mut self) -> Result<f64, String> {
        let mut bits = 0u64;
        for _ in 0..8 {
            bits = (bits << 8) | self.read_u8()? as u64;
        }
        Ok(f64::from_bits(bits))
    }

    fn read_u8(&mut self) -> Result<u8, String> {
        if self.pos >= self.limit {
            return Err("AMF0 数据越界".to_string());
        }
        let value = self.data[self.pos];
        self.pos += 1;
        Ok(value)
    }

    fn read_u16(&mut self) -> Result<u16, String> {
        Ok(((self.read_u8()? as u16) << 8) | self.read_u8()? as u16)
    }

    fn read_i32(&mut self) -> Result<i32, String> {
        let mut value = 0u32;
        for _ in 0..4 {
            value = (value << 8) | self.read_u8()? as u32;
        }
        Ok(value as i32)
    }

    fn skip(&mut self, count: usize) -> Result<(), String> {
        if count > self.limit - self.pos {
            return Err("AMF0 数据越界".to_string());
        }
        self.pos += count;
        Ok(())
    }

    fn read_utf8(&mut self, length: usize) -> Result<String, String> {
        if length > self.limit - self.pos {
            return Err(format!("AMF0 字符串长度非法: {}", length));
        }
        let value = String::from_utf8_lossy(&self.data[self.pos..self.pos + length]).into_owned();
        self.pos += length;
        Ok(value)
    }

    fn read_value(&mut self) -> Result<AmfValue, String> {
        let marker = self.read_u8()?;
        self.read_value_with_marker(marker)
    }

    fn read_value_with_marker(&mut self, marker: u8) -> Result<AmfValue, String> {
        match marker {
            TYPE_NUMBER => Ok(AmfValue::Number(self.read_number()?)),
            TYPE_BOOLEAN => Ok(AmfValue::Boolean(self.read_u8()? != 0)),
            TYPE_STRING => {
                let len = self.read_u16()? as usize;
                Ok(AmfValue::String(self.read_utf8(len)?))
            }
            TYPE_LONG_STRING => {
                let len = self.read_i32()?;
                if len < 0 {
                    return Err(format!("AMF0 字符串长度非法: {}", len));
                }
                Ok(AmfValue::String(self.read_utf8(len as usize)?))
            }
            TYPE_OBJECT => {
                let mut entries = Vec::new();
                self.read_properties(&mut entries)?;
                Ok(AmfValue::Object(entries))
            }
            TYPE_ECMA_ARRAY => {
                let _ = self.read_i32()?;
                let mut entries = Vec::new();
                self.read_properties(&mut entries)?;
                Ok(AmfValue::Object(entries))
            }
            TYPE_STRICT_ARRAY => {
                let count = self.read_i32()?;
                if !(0..=MAX_STRICT_ARRAY).contains(&count) {
                    return Err(format!("AMF0 Strict Array 长度非法: {}", count));
                }
                let mut list = Vec::with_capacity(count.min(64) as usize);
                for _ in 0..count {
                    if !self.has_remaining() {
                        break;
                    }
                    list.push(self.read_value()?);
                }
                Ok(AmfValue::StrictArray(list))
            }
            TYPE_DATE => {
                let millis = self.read_number()?;
                self.skip(2)?;
                Ok(AmfValue::Number(millis))
            }
            TYPE_REFERENCE => {
                self.skip(2)?;
                Ok(AmfValue::Null)
            }
            TYPE_NULL | TYPE_UNDEFINED => Ok(AmfValue::Null),
            other => Err(format!("不支持的 AMF0 类型: 0x{:x}", other)),
        }
    }

    fn read_properties(&mut self, entries: &mut Vec<(String, AmfValue)>) -> Result<(), String> {
        while self.has_remaining() {
            let name_length = self.read_u16()? as usize;
            if name_length == 0 {
                let marker = self.read_u8()?;
                if marker == TYPE_OBJECT_END {
                    return Ok(());
                }
                let value = self.read_value_with_marker(marker)?;
                object_set(entries, String::new(), value);
                continue;
            }
            let name = self.read_utf8(name_length)?;
            let value = self.read_value()?;
            object_set(entries, name, value);
        }
        Ok(())
    }
}

/// 依次编码多个 AMF0 值。
pub fn encode(values: &[AmfValue]) -> Vec<u8> {
    let mut out = Vec::with_capacity(256);
    for value in values {
        write_value(&mut out, value);
    }
    out
}

pub fn write_value(out: &mut Vec<u8>, value: &AmfValue) {
    match value {
        AmfValue::Null => out.push(TYPE_NULL),
        AmfValue::String(text) => write_string(out, text),
        AmfValue::Boolean(flag) => {
            out.push(TYPE_BOOLEAN);
            out.push(if *flag { 1 } else { 0 });
        }
        AmfValue::Number(number) => write_number(out, *number),
        AmfValue::Object(entries) => {
            out.push(TYPE_OBJECT);
            for (key, item) in entries {
                write_string_body(out, key);
                write_value(out, item);
            }
            out.extend_from_slice(&[0x00, 0x00, TYPE_OBJECT_END]);
        }
        AmfValue::StrictArray(list) => {
            out.push(TYPE_STRICT_ARRAY);
            out.extend_from_slice(&(list.len() as u32).to_be_bytes());
            for item in list {
                write_value(out, item);
            }
        }
    }
}

fn write_number(out: &mut Vec<u8>, value: f64) {
    out.push(TYPE_NUMBER);
    out.extend_from_slice(&value.to_bits().to_be_bytes());
}

fn write_string(out: &mut Vec<u8>, value: &str) {
    let bytes = value.as_bytes();
    if bytes.len() <= 0xFFFF {
        out.push(TYPE_STRING);
        out.extend_from_slice(&(bytes.len() as u16).to_be_bytes());
    } else {
        out.push(TYPE_LONG_STRING);
        out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    }
    out.extend_from_slice(bytes);
}

fn write_string_body(out: &mut Vec<u8>, value: &str) {
    let bytes = value.as_bytes();
    let length = bytes.len().min(0xFFFF);
    out.extend_from_slice(&(length as u16).to_be_bytes());
    out.extend_from_slice(&bytes[..length]);
}

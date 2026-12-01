// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Compact, bounds-checked Little-Endian binary wire codec for JNI frames.
//!
//! Malformed or truncated buffers never panic; all `WireReader` operations
//! return `Option<T>`.

/// Little-Endian magic header bytes `b"BB10"` (`0x42, 0x42, 0x31, 0x30`).
pub const MAGIC: u32 = 0x3031_4242;

/// Wire protocol version.
pub const VERSION: u8 = 1;

/// Byte length of the `[MAGIC: u32][VERSION: u8]` frame header.
pub const HEADER_LEN: usize = 5;

/// Response frame status byte indicating success.
pub const STATUS_OK: u8 = 0;

/// Response frame status byte indicating invalid input or unsupported op.
pub const STATUS_ERR: u8 = 1;

/// Zero-copy, bounds-checked Little-Endian reader over a byte slice.
#[derive(Debug, Clone)]
pub struct WireReader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> WireReader<'a> {
    /// Wraps `buf` at byte cursor `0` without reading a frame header.
    #[inline]
    pub fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    /// Creates a reader and validates the `[MAGIC][VERSION]` request frame header.
    #[inline]
    pub fn from_request_frame(buf: &'a [u8]) -> Option<Self> {
        let mut reader = Self::new(buf);
        reader.read_header()?;
        Some(reader)
    }

    /// Creates a reader, validates `[MAGIC][VERSION]`, and reads the response `status` byte.
    #[inline]
    pub fn from_response_frame(buf: &'a [u8]) -> Option<(u8, Self)> {
        let mut reader = Self::new(buf);
        reader.read_header()?;
        let status = reader.read_u8()?;
        Some((status, reader))
    }

    /// Returns the current byte cursor offset into the underlying slice.
    #[inline]
    pub fn position(&self) -> usize {
        self.pos
    }

    /// Returns the number of unread bytes remaining in the slice.
    #[inline]
    pub fn remaining(&self) -> usize {
        self.buf.len().saturating_sub(self.pos)
    }

    /// Returns `true` when all bytes in the slice have been consumed.
    #[inline]
    pub fn is_empty(&self) -> bool {
        self.remaining() == 0
    }

    /// Reads and validates `[MAGIC: u32][VERSION: u8]`.
    #[inline]
    pub fn read_header(&mut self) -> Option<()> {
        let magic = self.read_u32()?;
        let version = self.read_u8()?;
        if magic == MAGIC && version == VERSION {
            Some(())
        } else {
            None
        }
    }

    /// Reads exactly `len` bytes if available without overflowing `usize`.
    #[inline]
    pub fn read_bytes(&mut self, len: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(len)?;
        let slice = self.buf.get(self.pos..end)?;
        self.pos = end;
        Some(slice)
    }

    /// Reads a single `u8` byte.
    #[inline]
    pub fn read_u8(&mut self) -> Option<u8> {
        let bytes = self.read_bytes(1)?;
        Some(bytes[0])
    }

    /// Reads a Little-Endian `u16`.
    #[inline]
    pub fn read_u16(&mut self) -> Option<u16> {
        let bytes = self.read_bytes(2)?;
        Some(u16::from_le_bytes([bytes[0], bytes[1]]))
    }

    /// Reads a Little-Endian `u32`.
    #[inline]
    pub fn read_u32(&mut self) -> Option<u32> {
        let bytes = self.read_bytes(4)?;
        Some(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    /// Reads a Little-Endian `i32`.
    #[inline]
    pub fn read_i32(&mut self) -> Option<i32> {
        let bytes = self.read_bytes(4)?;
        Some(i32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    /// Reads a Little-Endian `i64`.
    #[inline]
    pub fn read_i64(&mut self) -> Option<i64> {
        let bytes = self.read_bytes(8)?;
        Some(i64::from_le_bytes([
            bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7],
        ]))
    }

    /// Reads an IEEE-754 Little-Endian `f32`.
    #[inline]
    pub fn read_f32(&mut self) -> Option<f32> {
        let bits = self.read_u32()?;
        Some(f32::from_bits(bits))
    }

    /// Reads a strict `bool` byte (`0 => false`, `1 => true`, anything else `None`).
    #[inline]
    pub fn read_bool(&mut self) -> Option<bool> {
        match self.read_u8()? {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }

    /// Reads a length-prefixed (`u32` byte length) UTF-8 string slice.
    #[inline]
    pub fn read_str(&mut self) -> Option<&'a str> {
        let byte_len = usize::try_from(self.read_u32()?).ok()?;
        let bytes = self.read_bytes(byte_len)?;
        std::str::from_utf8(bytes).ok()
    }

    /// Reads an owned UTF-8 `String`.
    #[inline]
    pub fn read_string(&mut self) -> Option<String> {
        self.read_str().map(str::to_owned)
    }

    /// Reads UTF-16 highlight spans encoded as `u16 count` + `(u16 start, u16 end)` pairs.
    pub fn read_spans(&mut self) -> Option<Vec<(u16, u16)>> {
        let count = usize::from(self.read_u16()?);
        let byte_len = count.checked_mul(4)?;
        if self.remaining() < byte_len {
            return None;
        }
        let mut spans = Vec::with_capacity(count);
        for _ in 0..count {
            let start = self.read_u16()?;
            let end = self.read_u16()?;
            spans.push((start, end));
        }
        Some(spans)
    }

    /// Validates that at least `count * min_item_bytes` remain before allocating a collection.
    #[inline]
    pub fn check_collection_cap(&self, count: usize, min_item_bytes: usize) -> Option<usize> {
        let needed = count.checked_mul(min_item_bytes)?;
        if self.remaining() < needed {
            None
        } else {
            Some(count)
        }
    }
}

/// Compact Little-Endian binary frame writer.
#[derive(Debug, Clone, Default)]
pub struct WireWriter {
    buf: Vec<u8>,
}

impl WireWriter {
    /// Creates an empty `WireWriter`.
    #[inline]
    pub fn new() -> Self {
        Self { buf: Vec::new() }
    }

    /// Creates an empty `WireWriter` pre-allocated for `cap` bytes.
    #[inline]
    pub fn with_capacity(cap: usize) -> Self {
        Self {
            buf: Vec::with_capacity(cap),
        }
    }

    /// Starts a request frame with `[MAGIC][VERSION]`.
    #[inline]
    pub fn new_request(payload_cap: usize) -> Self {
        let mut w = Self::with_capacity(HEADER_LEN.saturating_add(payload_cap));
        w.write_header();
        w
    }

    /// Starts a successful response frame with `[MAGIC][VERSION][STATUS_OK]`.
    #[inline]
    pub fn new_ok_response(payload_cap: usize) -> Self {
        let mut w = Self::with_capacity(HEADER_LEN.saturating_add(1).saturating_add(payload_cap));
        w.write_header();
        w.write_u8(STATUS_OK);
        w
    }

    /// Builds a minimal error response frame `[MAGIC][VERSION][STATUS_ERR]`.
    #[inline]
    pub fn new_err_response() -> Self {
        let mut w = Self::with_capacity(HEADER_LEN + 1);
        w.write_header();
        w.write_u8(STATUS_ERR);
        w
    }

    /// Writes `[MAGIC: u32][VERSION: u8]`.
    #[inline]
    pub fn write_header(&mut self) {
        self.write_u32(MAGIC);
        self.write_u8(VERSION);
    }

    /// Appends raw `bytes` to the frame buffer.
    #[inline]
    pub fn write_bytes(&mut self, bytes: &[u8]) {
        self.buf.extend_from_slice(bytes);
    }

    /// Appends a single `u8` byte.
    #[inline]
    pub fn write_u8(&mut self, v: u8) {
        self.buf.push(v);
    }

    /// Appends a Little-Endian `u16`.
    #[inline]
    pub fn write_u16(&mut self, v: u16) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }

    /// Appends a Little-Endian `u32`.
    #[inline]
    pub fn write_u32(&mut self, v: u32) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }

    /// Appends a Little-Endian `i32`.
    #[inline]
    pub fn write_i32(&mut self, v: i32) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }

    /// Appends a Little-Endian `i64`.
    #[inline]
    pub fn write_i64(&mut self, v: i64) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }

    /// Appends an IEEE-754 Little-Endian `f32`.
    #[inline]
    pub fn write_f32(&mut self, v: f32) {
        self.write_u32(v.to_bits());
    }

    /// Appends a `bool` as `1u8` (`true`) or `0u8` (`false`).
    #[inline]
    pub fn write_bool(&mut self, v: bool) {
        self.buf.push(u8::from(v));
    }

    /// Writes a UTF-8 string prefixed by its `u32` byte length.
    #[inline]
    pub fn write_str(&mut self, s: &str) {
        let slice = if s.len() <= u32::MAX as usize {
            s
        } else {
            let mut end = u32::MAX as usize;
            while end > 0 && !s.is_char_boundary(end) {
                end -= 1;
            }
            &s[..end]
        };
        self.write_u32(slice.len() as u32);
        self.buf.extend_from_slice(slice.as_bytes());
    }

    /// Writes UTF-16 highlight spans as `u16 count` + `(u16 start, u16 end)` pairs.
    #[inline]
    pub fn write_spans(&mut self, spans: &[(u16, u16)]) {
        let count = spans.len().min(u16::MAX as usize);
        self.write_u16(count as u16);
        for &(start, end) in &spans[..count] {
            self.write_u16(start);
            self.write_u16(end);
        }
    }

    /// Returns the number of bytes written so far.
    #[inline]
    pub fn len(&self) -> usize {
        self.buf.len()
    }

    /// Returns `true` if no bytes have been written.
    #[inline]
    pub fn is_empty(&self) -> bool {
        self.buf.is_empty()
    }

    /// Borrows the encoded byte slice.
    #[inline]
    pub fn as_slice(&self) -> &[u8] {
        &self.buf
    }

    /// Consumes the writer and returns the underlying `Vec<u8>`.
    #[inline]
    pub fn into_vec(self) -> Vec<u8> {
        self.buf
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_all_primitives_and_spans() {
        let mut w = WireWriter::new_ok_response(128);
        w.write_u8(42);
        w.write_u16(65000);
        w.write_u32(0xDEAD_BEEF);
        w.write_i32(-123_456);
        w.write_i64(-9_876_543_210_123);
        w.write_f32(140.25);
        w.write_bool(true);
        w.write_bool(false);
        w.write_str("微信 BlackBerry 10 🚀");
        w.write_spans(&[(0, 2), (5, 15)]);

        let bytes = w.into_vec();
        assert_eq!(&bytes[..4], b"BB10");
        assert_eq!(bytes[4], VERSION);
        assert_eq!(bytes[5], STATUS_OK);

        let (status, mut r) = WireReader::from_response_frame(&bytes).expect("valid frame");
        assert_eq!(status, STATUS_OK);
        assert_eq!(r.read_u8(), Some(42));
        assert_eq!(r.read_u16(), Some(65000));
        assert_eq!(r.read_u32(), Some(0xDEAD_BEEF));
        assert_eq!(r.read_i32(), Some(-123_456));
        assert_eq!(r.read_i64(), Some(-9_876_543_210_123));
        assert_eq!(r.read_f32(), Some(140.25));
        assert_eq!(r.read_bool(), Some(true));
        assert_eq!(r.read_bool(), Some(false));
        assert_eq!(r.read_str(), Some("微信 BlackBerry 10 🚀"));
        assert_eq!(r.read_spans(), Some(vec![(0, 2), (5, 15)]));
        assert!(r.is_empty());
        assert_eq!(r.read_u8(), None);
    }

    #[test]
    fn malformed_and_truncated_buffers_never_panic() {
        assert!(WireReader::from_request_frame(&[]).is_none());
        assert!(WireReader::from_request_frame(b"BB1").is_none());
        assert!(WireReader::from_request_frame(b"XXXX\x01").is_none());
        assert!(WireReader::from_request_frame(b"BB10\x02").is_none());

        // Oversized string length must fail cleanly without panicking or allocating
        let mut w = WireWriter::new_request(8);
        w.write_u32(u32::MAX);
        let mut r = WireReader::from_request_frame(w.as_slice()).unwrap();
        assert_eq!(r.read_str(), None);

        // Invalid bool value (2) must return None
        let mut w2 = WireWriter::new_request(1);
        w2.write_u8(2);
        let mut r2 = WireReader::from_request_frame(w2.as_slice()).unwrap();
        assert_eq!(r2.read_bool(), None);

        // Invalid UTF-8 bytes must return None
        let mut w3 = WireWriter::new_request(8);
        w3.write_u32(2);
        w3.write_bytes(&[0xFF, 0xFE]);
        let mut r3 = WireReader::from_request_frame(w3.as_slice()).unwrap();
        assert_eq!(r3.read_str(), None);

        // Truncated span array must fail pre-allocation check
        let mut w4 = WireWriter::new_request(4);
        w4.write_u16(1000);
        w4.write_u16(0);
        let mut r4 = WireReader::from_request_frame(w4.as_slice()).unwrap();
        assert_eq!(r4.read_spans(), None);
    }
}

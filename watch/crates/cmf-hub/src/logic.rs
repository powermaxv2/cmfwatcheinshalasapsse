// Pure logic of CMF Hub (no Api): protocol, audio helpers, formatting. `cargo test` runs it on the host.
// The same wire format is implemented by the Android app (android/.../hub/HubProtocol.kt); docs/protocol.md.

pub const PREFIX: [u8; 2] = *b"CH";

// watch -> phone
pub const HELLO: u8 = 0x01;
pub const LIST_REQ: u8 = 0x10;
pub const PLAY: u8 = 0x11;
pub const CTRL: u8 = 0x12;
pub const CREDIT: u8 = 0x14;
pub const REC_META: u8 = 0x20;
pub const REC_CHUNK: u8 = 0x21;
pub const REC_END: u8 = 0x22;
pub const HS_REQ: u8 = 0x30;
pub const HS_TOGGLE: u8 = 0x31;
pub const HS_QR_REQ: u8 = 0x32;
pub const PHONE_REQ: u8 = 0x40;
pub const PHONE_ACT: u8 = 0x41;
// phone -> watch
pub const ITEM: u8 = 0x18;
pub const OPEN: u8 = 0x19;
pub const ADPCM: u8 = 0x1A;
pub const CLOSE: u8 = 0x1B;
pub const STATE: u8 = 0x1C;
pub const REC_ACK: u8 = 0x28;
pub const HS_STATE: u8 = 0x38;
pub const HS_CLIENT: u8 = 0x39;
pub const HS_QR_CHUNK: u8 = 0x3A;
pub const PHONE_STATE: u8 = 0x48;

pub const CTRL_PAUSE: u8 = 0;
pub const CTRL_NEXT: u8 = 1;
pub const CTRL_PREV: u8 = 2;
pub const CTRL_STOP: u8 = 3;
pub const CTRL_CAPTURE: u8 = 4;

pub const ACT_TORCH: u8 = 0;
pub const ACT_RINGER: u8 = 1;
pub const ACT_DND: u8 = 2;
pub const ACT_RING_LOUD: u8 = 3;
pub const ACT_LOCK: u8 = 4;

/// Longest record chunk of a voice memo (message max 128 = 2 prefix + 1 cmd + 2 id + 4 offset + data).
pub const CHUNK: usize = 110;

/// Builds `CH cmd body` into `out`; returns the length.
pub fn frame(out: &mut [u8], cmd: u8, body: &[u8]) -> usize {
    let n = 3 + body.len();
    out[..2].copy_from_slice(&PREFIX);
    out[2] = cmd;
    out[3..n].copy_from_slice(body);
    n
}

/// `(cmd, body)` of a `CH` message.
pub fn parse(msg: &[u8]) -> Option<(u8, &[u8])> {
    if msg.len() >= 3 && msg[..2] == PREFIX { Some((msg[2], &msg[3..])) } else { None }
}

pub fn u16le(b: &[u8], at: usize) -> Option<u16> {
    Some(u16::from_le_bytes([*b.get(at)?, *b.get(at + 1)?]))
}

pub fn i16le(b: &[u8], at: usize) -> Option<i16> {
    Some(i16::from_le_bytes([*b.get(at)?, *b.get(at + 1)?]))
}

pub fn u32le(b: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes([*b.get(at)?, *b.get(at + 1)?, *b.get(at + 2)?, *b.get(at + 3)?]))
}

// ---- crc32 (IEEE, the one of java.util.zip.CRC32) ----

pub fn crc32_update(mut crc: u32, data: &[u8]) -> u32 {
    crc = !crc;
    for &b in data {
        crc ^= u32::from(b);
        for _ in 0..8 {
            crc = if crc & 1 != 0 { (crc >> 1) ^ 0xEDB8_8320 } else { crc >> 1 };
        }
    }
    !crc
}

// ---- audio ----

/// 10.667 kHz -> 16 kHz (x3/2) by linear interpolation: three outputs for every two inputs.
pub struct Upsampler {
    prev: i32,
    n: u32, // inputs seen
    k: u32, // next output index
}

impl Upsampler {
    pub const fn new() -> Self {
        Upsampler { prev: 0, n: 0, k: 1 }
    }

    /// Pushes one input sample; calls `out` for each output sample it completes.
    pub fn push(&mut self, x: i16, mut out: impl FnMut(i16)) {
        let x = i32::from(x);
        self.n += 1;
        // outputs k with 3(n-1) < 2k <= 3n
        while 2 * self.k <= 3 * self.n {
            let frac = (2 * self.k - 3 * (self.n - 1)) as i32; // 1..=3 thirds
            out((self.prev + (x - self.prev) * frac / 3) as i16);
            self.k += 1;
        }
        self.prev = x;
    }
}

/// Two cascaded one-pole low-passes (a = 0.75): takes the mirror image of the 2->3 upsampling down.
pub struct Smooth {
    a: i32,
    b: i32,
}

impl Smooth {
    pub const fn new() -> Self {
        Smooth { a: 0, b: 0 }
    }

    pub fn run(&mut self, x: i16) -> i16 {
        self.a += (i32::from(x) - self.a) * 3 / 4;
        self.b += (self.a - self.b) * 3 / 4;
        self.b as i16
    }
}

/// Q15 gain for a volume 0..=100 (squared, so the crown's steps sound even; the stock level is all or nothing).
pub fn gain_q15(percent: u8) -> i32 {
    let p = i32::from(percent.min(100));
    p * p * 32768 / 10_000
}

pub fn apply_gain(x: i16, gain: i32) -> i16 {
    ((i32::from(x) * gain) >> 15) as i16
}

// ---- formatting ----

/// Fixed text buffer (no heap) with the few writers the screens need.
pub struct Text<const N: usize> {
    buf: [u8; N],
    len: usize,
}

impl<const N: usize> Text<N> {
    pub const fn new() -> Self {
        Text { buf: [0; N], len: 0 }
    }

    pub fn str(&mut self, s: &str) -> &mut Self {
        for &b in s.as_bytes() {
            if self.len < N {
                self.buf[self.len] = b;
                self.len += 1;
            }
        }
        self
    }

    pub fn num(&mut self, mut v: u32) -> &mut Self {
        let mut d = [0u8; 10];
        let mut i = d.len();
        loop {
            i -= 1;
            d[i] = b'0' + (v % 10) as u8;
            v /= 10;
            if v == 0 {
                break;
            }
        }
        for &c in &d[i..] {
            if self.len < N {
                self.buf[self.len] = c;
                self.len += 1;
            }
        }
        self
    }

    pub fn num2(&mut self, v: u32) -> &mut Self {
        if v < 10 {
            self.str("0");
        }
        self.num(v)
    }

    pub fn as_str(&self) -> &str {
        core::str::from_utf8(&self.buf[..self.len]).unwrap_or("?")
    }
}

/// 45s, 12m, 1h05
pub fn duration(t: &mut Text<16>, secs: u32) {
    if secs < 60 {
        t.num(secs).str("s");
    } else if secs < 3600 {
        t.num(secs / 60).str("m");
    } else {
        t.num(secs / 3600).str("h").num2(secs % 3600 / 60);
    }
}

/// 0:07, 12:30
pub fn clock(t: &mut Text<16>, secs: u32) {
    t.num(secs / 60).str(":").num2(secs % 60);
}

/// kilobytes -> "850 Ko", "420 Mo", "1.4 Go"
pub fn size(t: &mut Text<16>, kb: u32) {
    if kb < 1024 {
        t.num(kb).str(" Ko");
    } else if kb < 1024 * 1024 {
        t.num(kb / 1024).str(" Mo");
    } else {
        let tenth = (kb / 1024) * 10 / 1024;
        t.num(tenth / 10).str(".").num(tenth % 10).str(" Go");
    }
}

/// `r<id>.adp`
pub fn rec_name(id: u16) -> Text<16> {
    let mut t = Text::new();
    t.str("r").num(u32::from(id)).str(".adp");
    t
}

// ---- voice memo index (kept in the app's 4 KiB blob) ----

pub const MAX_MEMOS: usize = 8;

#[derive(Clone, Copy, Default, PartialEq, Debug)]
pub struct Memo {
    pub id: u16,
    pub secs: u16,
    pub bytes: u32,
    pub crc: u32,
}

#[derive(Clone, Copy, Default, PartialEq, Debug)]
pub struct Index {
    pub next_id: u16,
    pub n: u8,
    pub memos: [Memo; MAX_MEMOS],
}

const MEMO_LEN: usize = 12;
pub const INDEX_LEN: usize = 7 + MAX_MEMOS * MEMO_LEN;

impl Index {
    pub const fn new() -> Self {
        Index { next_id: 1, n: 0, memos: [Memo { id: 0, secs: 0, bytes: 0, crc: 0 }; MAX_MEMOS] }
    }

    pub fn encode(&self, out: &mut [u8; INDEX_LEN]) {
        out[..4].copy_from_slice(b"CHI1");
        out[4..6].copy_from_slice(&self.next_id.to_le_bytes());
        out[6] = self.n;
        for (i, m) in self.memos.iter().enumerate() {
            let o = 7 + i * MEMO_LEN;
            out[o..o + 2].copy_from_slice(&m.id.to_le_bytes());
            out[o + 2..o + 4].copy_from_slice(&m.secs.to_le_bytes());
            out[o + 4..o + 8].copy_from_slice(&m.bytes.to_le_bytes());
            out[o + 8..o + 12].copy_from_slice(&m.crc.to_le_bytes());
        }
    }

    pub fn decode(b: &[u8]) -> Index {
        let mut ix = Index::new();
        if b.len() < INDEX_LEN - 1 || &b[..4] != b"CHI1" {
            return ix;
        }
        ix.next_id = u16le(b, 4).unwrap_or(1).max(1);
        ix.n = b[6].min(MAX_MEMOS as u8);
        for i in 0..ix.n as usize {
            let o = 7 + i * MEMO_LEN;
            ix.memos[i] = Memo {
                id: u16le(b, o).unwrap_or(0),
                secs: u16le(b, o + 2).unwrap_or(0),
                bytes: u32le(b, o + 4).unwrap_or(0),
                crc: u32le(b, o + 8).unwrap_or(0),
            };
        }
        ix
    }

    /// False when the index is full.
    pub fn add(&mut self, m: Memo) -> bool {
        if self.n as usize >= MAX_MEMOS {
            return false;
        }
        self.memos[self.n as usize] = m;
        self.n += 1;
        true
    }

    pub fn remove(&mut self, id: u16) {
        let n = self.n as usize;
        if let Some(i) = self.memos[..n].iter().position(|m| m.id == id) {
            self.memos.copy_within(i + 1..n, i);
            self.n -= 1;
        }
    }

    pub fn find(&self, id: u16) -> Option<Memo> {
        self.memos[..self.n as usize].iter().find(|m| m.id == id).copied()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_round_trip() {
        let mut b = [0u8; 16];
        let n = frame(&mut b, PLAY, &[7, 0]);
        assert_eq!(&b[..n], b"CH\x11\x07\x00");
        assert_eq!(parse(&b[..n]), Some((PLAY, &[7u8, 0][..])));
        assert_eq!(parse(b"R1Q"), None);
        assert_eq!(parse(b"CH"), None);
    }

    #[test]
    fn crc_matches_java() {
        assert_eq!(crc32_update(0, b"123456789"), 0xCBF4_3926);
        let a = crc32_update(0, b"1234");
        assert_eq!(crc32_update(a, b"56789"), 0xCBF4_3926);
    }

    #[test]
    fn upsampler_makes_three_for_two() {
        let mut u = Upsampler::new();
        let mut out = [0i16; 400];
        let mut n = 0;
        for i in 0..200 {
            u.push((i * 100) as i16, |s| {
                out[n] = s;
                n += 1;
            });
        }
        assert_eq!(n, 300);
        // a ramp stays a ramp: monotonic
        assert!(out[..n].windows(2).all(|w| w[1] >= w[0]));
    }

    #[test]
    fn gain_is_squared_and_bounded() {
        assert_eq!(gain_q15(0), 0);
        assert_eq!(gain_q15(100), 32768);
        assert_eq!(gain_q15(50), 8192);
        assert_eq!(apply_gain(1000, gain_q15(100)), 1000);
        assert_eq!(apply_gain(-1000, gain_q15(50)), -250);
    }

    #[test]
    fn smooth_settles() {
        let mut s = Smooth::new();
        let mut y = 0;
        for _ in 0..40 {
            y = s.run(10_000);
        }
        assert!(y > 9_900);
    }

    #[test]
    fn formatting() {
        let mut t = Text::<16>::new();
        duration(&mut t, 45);
        assert_eq!(t.as_str(), "45s");
        let mut t = Text::<16>::new();
        duration(&mut t, 3900);
        assert_eq!(t.as_str(), "1h05");
        let mut t = Text::<16>::new();
        duration(&mut t, 720);
        assert_eq!(t.as_str(), "12m");
        let mut t = Text::<16>::new();
        clock(&mut t, 67);
        assert_eq!(t.as_str(), "1:07");
        let mut t = Text::<16>::new();
        size(&mut t, 430_080);
        assert_eq!(t.as_str(), "420 Mo");
        let mut t = Text::<16>::new();
        size(&mut t, 1_468_800);
        assert_eq!(t.as_str(), "1.4 Go");
        assert_eq!(rec_name(12).as_str(), "r12.adp");
    }

    #[test]
    fn index_round_trip() {
        let mut ix = Index::new();
        assert!(ix.add(Memo { id: 1, secs: 30, bytes: 123_000, crc: 0xDEAD_BEEF }));
        assert!(ix.add(Memo { id: 2, secs: 5, bytes: 1_000, crc: 7 }));
        ix.next_id = 3;
        let mut b = [0u8; INDEX_LEN];
        ix.encode(&mut b);
        assert_eq!(Index::decode(&b), ix);
        ix.remove(1);
        assert_eq!(ix.n, 1);
        assert_eq!(ix.memos[0].id, 2);
        assert_eq!(Index::decode(&[0; 5]).next_id, 1);
    }

    #[test]
    fn qr_renders_scaled_and_centered() {
        // 21x21 QR with top-left module (0,0) dark and (1,0) light
        let mut bits = [0u8; 64];
        bits[0] = 0x80; // bit 0 (MSB first) = dark
        let mut px = [0u16; 145 * 145];
        render_qr_rgb565(&bits, 21, &mut px, 145);
        // scale = 145 / 21 = 6, drawn = 126, pad = (145 - 126) / 2 = 9
        assert_eq!(px[0], 0xFFFF, "top-left margin is white");
        assert_eq!(px[9 * 145 + 9], 0x0000, "module (0,0) is black");
        assert_eq!(px[14 * 145 + 14], 0x0000, "module (0,0) bottom-right pixel is black");
        assert_eq!(px[9 * 145 + 15], 0xFFFF, "module (1,0) is white");
    }
}

/// Renders a packed 1-bit QR matrix (`modules x modules`, MSB-first per byte) into a `side x side` RGB565 buffer
/// using crisp integer scaling, centered on a white background (`0xFFFF`).
pub fn render_qr_rgb565(bits: &[u8], modules: usize, dst: &mut [u16], side: usize) {
    dst.fill(0xFFFF);
    if modules == 0 || modules > side || dst.len() < side * side {
        return;
    }
    let scale = side / modules;
    if scale == 0 {
        return;
    }
    let drawn = modules * scale;
    let pad = (side - drawn) / 2;
    for my in 0..modules {
        let row_y = pad + my * scale;
        for mx in 0..modules {
            let bit_idx = my * modules + mx;
            let byte = bits.get(bit_idx >> 3).copied().unwrap_or(0);
            let dark = (byte & (0x80 >> (bit_idx & 7))) != 0;
            if dark {
                let col_x = pad + mx * scale;
                for dy in 0..scale {
                    let base = (row_y + dy) * side + col_x;
                    for dx in 0..scale {
                        dst[base + dx] = 0x0000;
                    }
                }
            }
        }
    }
}

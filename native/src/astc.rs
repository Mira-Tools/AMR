//! ASTC in both directions. Pictures are cut into strips of whole block rows,
//! so several workers share one page and no side needs a full-size copy.
use crate::work::{each, threads};
use std::ffi::{c_int, c_void};
use std::ptr::null;
use std::sync::{Arc, Mutex};

extern "C" {
    fn amr_astc_open(block: u32, quality: f32, decode: c_int, parent: *const c_void) -> *mut c_void;
    fn amr_astc_close(context: *mut c_void);
    fn amr_astc_encode(
        context: *mut c_void, pixels: *mut c_void, width: u32, height: u32, kind: c_int, out: *mut u8, size: usize,
    ) -> c_int;
    fn amr_astc_decode(
        context: *mut c_void, data: *const u8, size: usize, pixels: *mut c_void, width: u32, height: u32,
    ) -> c_int;
}

/// What of a pixel goes into the texture.
#[derive(Clone, Copy, PartialEq)]
pub enum Kind {
    Colour = 0,
    Opaque = 1,
    Coverage = 2,
}

struct Tables(*mut c_void);
// The block tables never change once they are built.
unsafe impl Send for Tables {}
unsafe impl Sync for Tables {}
impl Drop for Tables {
    fn drop(&mut self) {
        unsafe { amr_astc_close(self.0) }
    }
}

/// One worker's codec. It borrows the tables of the one it was made from.
pub struct Codec {
    context: *mut c_void,
    _tables: Arc<Tables>,
}
impl Drop for Codec {
    fn drop(&mut self) {
        unsafe { amr_astc_close(self.context) }
    }
}

/// Tables take milliseconds and megabytes to build. A page of artwork and its
/// neighbours use the same few block sizes, so the last ones are kept.
type Key = (u32, u32, bool);
static RECENT: Mutex<Vec<(Key, Arc<Tables>)>> = Mutex::new(Vec::new());

fn tables(block: u32, quality: f32, decode: bool) -> Option<Arc<Tables>> {
    let key = (block, quality.to_bits(), decode);
    let mut recent = RECENT.lock().unwrap_or_else(|it| it.into_inner());
    if let Some(at) = recent.iter().position(|it| it.0 == key) {
        let found = recent.remove(at);
        let result = found.1.clone();
        recent.push(found);
        return Some(result);
    }
    let context = unsafe { amr_astc_open(block, quality, decode as c_int, null()) };
    if context.is_null() {
        return None;
    }
    let made = Arc::new(Tables(context));
    if recent.len() >= 3 {
        recent.remove(0);
    }
    recent.push((key, made.clone()));
    Some(made)
}

impl Codec {
    fn open(tables: &Arc<Tables>) -> Option<Codec> {
        let context = unsafe { amr_astc_open(0, 0.0, 0, tables.0) };
        (!context.is_null()).then(|| Codec { context, _tables: tables.clone() })
    }

    pub fn decoder(block: usize) -> Option<Codec> {
        Codec::open(&tables(block as u32, 0.0, true)?)
    }

    pub fn decode(&mut self, data: &[u8], width: usize, pixels: &mut [u32]) -> bool {
        let height = pixels.len() / width;
        unsafe {
            amr_astc_decode(
                self.context, data.as_ptr(), data.len(), pixels.as_mut_ptr().cast(), width as u32, height as u32,
            ) != 0
        }
    }
}

pub fn size(width: usize, height: usize, block: usize) -> usize {
    width.div_ceil(block) * height.div_ceil(block) * 16
}

/// `fill` writes the pixels of a strip in the order they are stored, starting at the given row.
pub fn encode(
    width: usize, height: usize, block: usize, quality: f32, kind: Kind, fill: impl Fn(usize, &mut [u32]) + Sync,
) -> Option<Vec<u8>> {
    let tables = tables(block as u32, quality, false)?;
    let mut out = vec![0u8; size(width, height, block)];
    let rows = block * 8;
    let strips: Vec<_> = out.chunks_mut(size(width, rows, block)).enumerate().collect();
    let ok = each(
        strips,
        threads(8),
        || (Codec::open(&tables), Vec::<u32>::new()),
        |(codec, pixels), (index, target)| {
            let Some(codec) = codec else { return false };
            let first = index * rows;
            let count = rows.min(height - first);
            pixels.resize(width * count, 0);
            fill(first, pixels);
            unsafe {
                amr_astc_encode(
                    codec.context, pixels.as_mut_ptr().cast(), width as u32, count as u32, kind as c_int,
                    target.as_mut_ptr(), target.len(),
                ) != 0
            }
        },
    );
    ok.then_some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pixels::Texture;

    /// Speed and loss by effort, on demand: cargo test --release -- --ignored --nocapture figures
    #[test]
    #[ignore]
    fn figures() {
        let n = 2048usize;
        let at = |x: usize, y: usize| {
            let (u, v) = (x as f32 / n as f32, y as f32 / n as f32);
            let ink = if ((u - 0.4).hypot(v - 0.3) * 60.0).fract() < 0.06 { 0.2 } else { 1.0 };
            let c = |v: f32| (v * ink * 255.0) as u32;
            0xff00_0000 | c(0.9 - 0.3 * u) << 16 | c(0.6 + 0.3 * v) << 8 | c(0.5 + 0.4 * u * v)
        };
        let source: Vec<u32> = (0..n * n).map(|i| at(i % n, i / n)).collect();
        for (block, effort) in [(5, 10.0), (5, 10.0), (4, 10.0), (6, 10.0), (5, 30.0), (5, 60.0)] {
            let start = std::time::Instant::now();
            tables(block as u32, effort, false);
            let built = start.elapsed().as_secs_f64();
            let start = std::time::Instant::now();
            let data = encode(n, n, block, effort, Kind::Colour, |first, out| {
                for (i, row) in out.chunks_exact_mut(n).enumerate() {
                    row.copy_from_slice(&source[(n - 1 - first - i) * n..][..n]);
                }
            })
            .unwrap();
            let time = start.elapsed().as_secs_f64();
            let start = std::time::Instant::now();
            let mut out = vec![0; n * n];
            assert!(Texture { data: &data, w: n, h: n, format: 44 + block as i32 }.read(n, 1, &mut out));
            let read = start.elapsed().as_secs_f64();
            let sum: f64 = out.iter().zip(&source).flat_map(|(a, b)| {
                let (a, b) = (a.to_le_bytes(), b.to_le_bytes());
                (0..3).map(move |i| (a[i] as f64 - b[i] as f64).powi(2))
            }).sum();
            println!("{block}x{block} effort {effort}: tables {:.0} ms, encode {:.0} ms = {:.1} Mpx/s, decode {:.0} ms, {:.2} dB",
                built * 1e3, time * 1e3, (n * n) as f64 / time / 1e6, read * 1e3, 10.0 * (255.0 * 255.0 / (sum / (n * n * 3) as f64)).log10());
        }
    }

    #[test]
    fn every_block_size_survives_at_odd_dimensions() {
        let (w, h) = (531, 263);
        let at = |x: usize, y: usize| {
            let wave = |v: usize, n: f32| ((v as f32 / n).sin() * 90.0 + 128.0) as u32;
            wave(x, 31.0) << 16 | wave(y, 23.0) << 8 | wave(x + y, 47.0) | wave(x * 2 + y, 61.0) << 24
        };
        for (block, format) in [(4, 48), (5, 49), (6, 50)] {
            for (kind, limit) in [(Kind::Colour, 4.0), (Kind::Coverage, 2.0)] {
                let data = encode(w, h, block, 10.0, kind, |first, out| {
                    for (i, p) in out.iter_mut().enumerate() {
                        *p = at(i % w, h - 1 - first - i / w);
                    }
                })
                .unwrap();
                assert_eq!(data.len(), size(w, h, block));
                let mut out = vec![0; w * h];
                assert!(Texture { data: &data, w, h, format }.read(w, 1, &mut out));
                let mut sum = 0f64;
                for (i, p) in out.iter().enumerate() {
                    let source = at(i % w, i / w);
                    let expected = match kind {
                        Kind::Coverage => 0xff00_0000 | (source >> 24) * 0x010101,
                        _ => source,
                    };
                    for (a, b) in p.to_le_bytes().iter().zip(expected.to_le_bytes()) {
                        sum += (*a as f64 - b as f64).powi(2);
                    }
                }
                let error = (sum / (w * h * 4) as f64).sqrt();
                assert!(error < limit, "{block}x{block}: {error}");
            }
        }
    }
}

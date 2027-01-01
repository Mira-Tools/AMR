//! Every texture format the game or a Mod uses, read into 0xAARRGGBB words with
//! the top row first. A smaller picture is averaged while it is read.
use crate::astc::Codec;
use crate::work::{each, threads};

pub const MAX_SIDE: usize = 8192;

/// Mip 0 as Unity stores it: bottom row first, whole blocks.
#[derive(Clone, Copy)]
pub struct Texture<'a> {
    pub data: &'a [u8],
    pub w: usize,
    pub h: usize,
    pub format: i32,
}

/// Block side and block size in bytes, 1 and the pixel size for plain formats.
fn layout(format: i32) -> Option<(usize, usize)> {
    Some(match format {
        1 | 63 => (1, 1),
        2 | 7 | 13 => (1, 2),
        3 => (1, 3),
        4 | 5 | 14 => (1, 4),
        10 | 26 | 34 | 45 | 46 => (4, 8),
        12 | 25 | 27 | 47 => (4, 16),
        48 | 54 | 66 => (4, 16),
        49 | 55 | 67 => (5, 16),
        50 | 56 | 68 => (6, 16),
        51 | 57 | 69 => (8, 16),
        52 | 58 | 70 => (10, 16),
        53 | 59 | 71 => (12, 16),
        _ => return None,
    })
}

fn argb(a: u8, r: u8, g: u8, b: u8) -> u32 {
    u32::from_le_bytes([b, g, r, a])
}

impl<'a> Texture<'a> {
    pub fn check(&self) -> Option<usize> {
        let (block, bytes) = layout(self.format)?;
        let sides = 1..=MAX_SIDE;
        let fits = sides.contains(&self.w) && sides.contains(&self.h)
            && self.data.len() >= self.w.div_ceil(block) * self.h.div_ceil(block) * bytes;
        fits.then_some(block)
    }

    /// Rows in stored order. `first` is the start of a block row and `out` holds whole rows.
    fn rows(&self, first: usize, out: &mut [u32], codec: &mut Option<Codec>) -> bool {
        let (block, bytes) = layout(self.format).unwrap();
        let count = out.len() / self.w;
        let stride = self.w.div_ceil(block) * bytes;
        let start = first / block * stride;
        let data = &self.data[start..start + count.div_ceil(block) * stride];
        match self.format {
            4 => {
                for (p, c) in out.iter_mut().zip(data.chunks_exact(4)) {
                    *p = u32::from_be_bytes([c[3], c[0], c[1], c[2]]);
                }
            }
            5 => {
                for (p, c) in out.iter_mut().zip(data.chunks_exact(4)) {
                    *p = u32::from_be_bytes([c[0], c[1], c[2], c[3]]);
                }
            }
            14 => {
                for (p, c) in out.iter_mut().zip(data.chunks_exact(4)) {
                    *p = u32::from_le_bytes([c[0], c[1], c[2], c[3]]);
                }
            }
            3 => {
                for (p, c) in out.iter_mut().zip(data.chunks_exact(3)) {
                    *p = argb(255, c[0], c[1], c[2]);
                }
            }
            1 => {
                for (p, &c) in out.iter_mut().zip(data) {
                    *p = argb(c, 255, 255, 255);
                }
            }
            63 => {
                for (p, &c) in out.iter_mut().zip(data) {
                    *p = argb(255, c, 0, 0);
                }
            }
            7 => {
                for (p, c) in out.iter_mut().zip(data.chunks_exact(2)) {
                    let v = u16::from_le_bytes([c[0], c[1]]);
                    let five = |x: u16| ((x & 31) << 3 | (x & 31) >> 2) as u8;
                    let six = |x: u16| ((x & 63) << 2 | (x & 63) >> 4) as u8;
                    *p = argb(255, five(v >> 11), six(v >> 5), five(v));
                }
            }
            2 | 13 => {
                for (p, c) in out.iter_mut().zip(data.chunks_exact(2)) {
                    let stored = u16::from_le_bytes([c[0], c[1]]);
                    let v = if self.format == 13 { stored.rotate_right(4) } else { stored };
                    let four = |shift: u16| ((v >> shift & 15) * 17) as u8;
                    *p = argb(four(12), four(8), four(4), four(0));
                }
            }
            34 | 45 => return texture2ddecoder::decode_etc2_rgb(data, self.w, count, out).is_ok(),
            46 => return texture2ddecoder::decode_etc2_rgba1(data, self.w, count, out).is_ok(),
            47 => return texture2ddecoder::decode_etc2_rgba8(data, self.w, count, out).is_ok(),
            10 | 12 | 25 | 26 | 27 => self.desktop(data, bytes, stride, out),
            _ => {
                if codec.is_none() {
                    *codec = Codec::decoder(block);
                }
                return codec.as_mut().is_some_and(|it| it.decode(data, self.w, out));
            }
        }
        true
    }

    fn desktop(&self, data: &[u8], bytes: usize, stride: usize, out: &mut [u32]) {
        let mut block = [0u8; 64];
        for (y, rows) in out.chunks_mut(self.w * 4).enumerate() {
            for (x, source) in data[y * stride..][..stride].chunks_exact(bytes).enumerate() {
                match self.format {
                    10 => bcdec_rs::bc1(source, &mut block, 16),
                    12 => bcdec_rs::bc3(source, &mut block, 16),
                    25 => bcdec_rs::bc7(source, &mut block, 16),
                    26 => bcdec_rs::bc4(source, &mut block, 4, false),
                    _ => bcdec_rs::bc5(source, &mut block, 8, false),
                }
                for (iy, row) in rows.chunks_mut(self.w).enumerate() {
                    for (ix, p) in row[x * 4..].iter_mut().take(4).enumerate() {
                        let i = iy * 4 + ix;
                        *p = match self.format {
                            26 => argb(255, block[i], 0, 0),
                            27 => argb(255, block[i * 2], block[i * 2 + 1], 0),
                            _ => {
                                let c = &block[i * 4..i * 4 + 4];
                                argb(c[3], c[0], c[1], c[2])
                            }
                        };
                    }
                }
            }
        }
    }

    /// Reads into a picture of `width` by `out.len() / width`. Every pixel is the mean of its cell:
    /// `step` pixels square, or an even share of the source when `step` is zero.
    pub fn read(&self, width: usize, step: usize, out: &mut [u32]) -> bool {
        let Some(block) = self.check() else { return false };
        let height = out.len() / width;
        if width == 0 || height == 0 || width > self.w || height > self.h || out.len() != width * height {
            return false;
        }
        let edge = |i: usize, n: usize, source: usize| if step > 0 { (i * step).min(source) } else { i * source / n };
        let full = width == self.w && height == self.h;
        let columns: Vec<usize> = (0..=width).map(|x| edge(x, width, self.w)).collect();
        // A band covers enough source rows to make decoding a shared block row twice cheap.
        let lines = (96 * height).div_ceil(self.h).max(1);
        let bands: Vec<_> = out.chunks_mut(width * lines).enumerate().collect();
        each(bands, threads(6), || (None, Vec::<u32>::new(), Vec::<[u32; 4]>::new()), |(codec, source, sums), (index, band)| {
            let from = index * lines;
            let to = from + band.len() / width;
            let (top, bottom) = (edge(from, height, self.h), edge(to, height, self.h));
            let first = (self.h - bottom) / block * block;
            let last = (self.h - top).next_multiple_of(block).min(self.h);
            source.resize((last - first) * self.w, 0);
            if !self.rows(first, source, codec) {
                return false;
            }
            let row = |y: usize| &source[(self.h - 1 - y - first) * self.w..][..self.w];
            if full {
                for (i, line) in band.chunks_mut(width).enumerate() {
                    line.copy_from_slice(row(from + i));
                }
                return true;
            }
            for (i, line) in band.chunks_mut(width).enumerate() {
                let (a, b) = (edge(from + i, height, self.h), edge(from + i + 1, height, self.h));
                sums.clear();
                sums.resize(width, [0; 4]);
                for y in a..b {
                    let pixels = row(y);
                    for (sum, span) in sums.iter_mut().zip(columns.windows(2)) {
                        for p in &pixels[span[0]..span[1]] {
                            for (s, c) in sum.iter_mut().zip(p.to_le_bytes()) {
                                *s += c as u32;
                            }
                        }
                    }
                }
                for ((p, sum), span) in line.iter_mut().zip(sums.iter()).zip(columns.windows(2)) {
                    let area = ((span[1] - span[0]) * (b - a)) as u32;
                    *p = u32::from_le_bytes(sum.map(|s| (s / area) as u8));
                }
            }
            true
        })
    }
}

pub struct Image {
    pub w: usize,
    pub h: usize,
    pub px: Vec<u32>,
}

/// Sets alpha from the red of a separate picture, bilinear at texel centres when the sizes differ.
pub fn cover(out: &mut [u32], width: usize, mask: &[u32], mask_width: usize) {
    let (height, mask_height) = (out.len() / width, mask.len() / mask_width);
    let apply = |p: &mut u32, a: u32| *p = *p & 0x00ff_ffff | a << 24;
    if width == mask_width && height == mask_height {
        for (p, m) in out.iter_mut().zip(mask) {
            apply(p, m >> 16 & 255);
        }
        return;
    }
    let steps = |n: usize, source: usize| -> Vec<(usize, usize, u32)> {
        (0..n)
            .map(|i| {
                let at = ((2 * i + 1) * source * 128 / n).saturating_sub(128).min((source - 1) * 256);
                (at >> 8, ((at >> 8) + 1).min(source - 1), (at & 255) as u32)
            })
            .collect()
    };
    let (xs, ys) = (steps(width, mask_width), steps(height, mask_height));
    let lines: Vec<_> = out.chunks_mut(width * 64).enumerate().collect();
    each(lines, threads(6), || (), |_, (index, band)| {
        for (i, line) in band.chunks_mut(width).enumerate() {
            let (y0, y1, fy) = ys[index * 64 + i];
            let (top, bottom) = (&mask[y0 * mask_width..][..mask_width], &mask[y1 * mask_width..][..mask_width]);
            for (p, &(x0, x1, fx)) in line.iter_mut().zip(&xs) {
                let mix = |row: &[u32]| (row[x0] >> 16 & 255) * (256 - fx) + (row[x1] >> 16 & 255) * fx;
                apply(p, (mix(top) * (256 - fy) + mix(bottom) * fy + 32768) >> 16);
            }
        }
        true
    });
}

/// Whether the colours are multiplied by alpha already. In half-transparent pixels no channel then
/// exceeds alpha, beyond compression noise. Straight artwork breaks that all along its edges.
pub fn premultiplied(pixels: &[u32]) -> bool {
    let (mut partial, mut over, mut transparent, mut coloured) = (0usize, 0usize, 0usize, 0usize);
    for p in pixels.iter().step_by((pixels.len() / 200_000).max(1)) {
        let [b, g, r, a] = p.to_le_bytes();
        let most = r.max(g).max(b) as u32;
        if a == 0 {
            transparent += 1;
            coloured += (most > 8) as usize;
        } else if (17..=239).contains(&a) {
            partial += 1;
            over += (most > a as u32 + 16) as usize;
        }
    }
    coloured <= transparent / 100 && (partial < 50 || over * 25 < partial)
}

/// The bytes a bitmap holds: R, G, B, A, multiplied by alpha.
pub fn to_bitmap(pixels: &mut [u32], premultiplied: bool) {
    let width = 1 << 16;
    let bands: Vec<_> = pixels.chunks_mut(width).collect();
    each(bands, threads(4), || (), |_, band| {
        for p in band {
            let [b, g, r, a] = p.to_le_bytes();
            // Compression can lift a colour above its alpha. One factor for all three keeps the hue.
            let peak = r.max(g).max(b) as u32;
            let (a, whole) = (a as u32, if !premultiplied { 255 } else { peak.max(a as u32) });
            let c = |v: u8| if whole == 0 { 0 } else { ((v as u32 * a + whole / 2) / whole) as u8 };
            *p = u32::from_le_bytes([c(r), c(g), c(b), a as u8]);
        }
        true
    });
}

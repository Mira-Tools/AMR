//! Where two pictures of one page differ, seen as they are drawn.
use crate::work::{each, threads};
use std::sync::Mutex;

pub struct Side<'a> {
    pub px: &'a [u32],
    pub w: usize,
    pub premultiplied: bool,
}

/// The four channels as they reach the screen.
fn shown(p: u32, premultiplied: bool) -> [i32; 4] {
    let c = p.to_le_bytes().map(|v| v as i32);
    if premultiplied {
        return c;
    }
    let part = |v: i32| (v * c[3] + 127) / 255;
    [part(c[0]), part(c[1]), part(c[2]), c[3]]
}

/// Enlarges `b` to the grid of `a`, bilinear in multiplied colours. Every cell keeps its largest
/// difference, so a single changed pixel survives the reduction. Returns how many pixels differ,
/// the largest difference and where it is.
pub fn differences(a: &Side, b: &Side, stride: usize, cells: &mut [u8]) -> Option<[u32; 3]> {
    let (w, h) = (a.w, a.px.len() / a.w);
    let bh = b.px.len() / b.w;
    let columns = w.div_ceil(stride);
    if w * h != a.px.len() || b.w * bh != b.px.len() || w == 0 || h == 0 || bh == 0 || cells.len() != columns * h.div_ceil(stride) {
        return None;
    }
    let resized = w != b.w || h != bh;
    let steps = |n: usize, source: usize| -> Vec<(usize, usize, i32)> {
        (0..n)
            .map(|i| {
                let at = ((2 * i + 1) * source * 128 / n).saturating_sub(128).min((source - 1) * 256);
                (at >> 8, ((at >> 8) + 1).min(source - 1), (at & 255) as i32)
            })
            .collect()
    };
    let (xs, ys) = (steps(w, b.w), steps(h, bh));
    let total = Mutex::new((0u32, 0u32, 0u32));
    let lines = 32;
    each(cells.chunks_mut(columns * lines).enumerate().collect(), threads(6), || (), |_, (index, band)| {
        let (mut changed, mut peak, mut at) = (0u32, 0i32, 0usize);
        for (i, cells) in band.chunks_mut(columns).enumerate() {
            let first = (index * lines + i) * stride;
            for y in first..(first + stride).min(h) {
                let row = &a.px[y * w..][..w];
                let (y0, y1, fy) = ys[y];
                let (top, bottom) = (&b.px[y0 * b.w..][..b.w], &b.px[y1 * b.w..][..b.w]);
                for (x, &p) in row.iter().enumerate() {
                    let other = if resized {
                        let (x0, x1, fx) = xs[x];
                        let [c00, c01, c10, c11] = [top[x0], top[x1], bottom[x0], bottom[x1]].map(|p| shown(p, b.premultiplied));
                        [0, 1, 2, 3].map(|k| {
                            let up = c00[k] * (256 - fx) + c01[k] * fx;
                            let low = c10[k] * (256 - fx) + c11[k] * fx;
                            (up * (256 - fy) + low * fy + 32768) >> 16
                        })
                    } else {
                        if p == b.px[y * w + x] && a.premultiplied == b.premultiplied {
                            continue;
                        }
                        shown(b.px[y * w + x], b.premultiplied)
                    };
                    let own = shown(p, a.premultiplied);
                    let delta = (0..4).map(|k| (own[k] - other[k]).abs()).max().unwrap();
                    if delta == 0 {
                        continue;
                    }
                    changed += 1;
                    if delta > peak {
                        (peak, at) = (delta, y * w + x);
                    }
                    let cell = &mut cells[x / stride];
                    *cell = (*cell).max(delta as u8);
                }
            }
        }
        let mut total = total.lock().unwrap();
        total.0 += changed;
        // The first of equal places, whichever worker found it.
        if peak as u32 > total.1 || peak as u32 == total.1 && peak > 0 && (at as u32) < total.2 {
            (total.1, total.2) = (peak as u32, at as u32);
        }
        true
    });
    let (changed, peak, at) = total.into_inner().unwrap();
    Some([changed, peak, at])
}

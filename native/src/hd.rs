//! What surrounds the enlargement of a page: clean colours in, one resize, one
//! return to the page's own alpha convention.
use crate::pixels::Image;
use crate::work::{each, threads};

/// Below this coverage a colour is mostly rounding, not artwork.
const FAINT: u32 = 12;

fn alpha(p: u32) -> u32 {
    p >> 24
}

/// Straight colours, continued a few texels into transparent areas. A picture filter then finds no
/// black rim around the parts of an atlas, and neighbours meet half way instead of mixing.
pub fn prepare(image: &mut Image, premultiplied: bool) {
    let (w, h) = (image.w, image.h);
    if premultiplied {
        let bands: Vec<_> = image.px.chunks_mut(w * 64).collect();
        each(bands, threads(6), || (), |_, band| {
            for p in band {
                let a = alpha(*p);
                if a > 0 && a < 255 {
                    let [b, g, r, _] = p.to_le_bytes();
                    let c = |v: u8| ((v as u32 * 255 + a / 2) / a).min(255) as u8;
                    *p = u32::from_le_bytes([c(b), c(g), c(r), a as u8]);
                }
            }
            true
        });
    }
    let mut known: Vec<bool> = image.px.iter().map(|&p| alpha(p) >= FAINT).collect();
    if known.iter().all(|&it| it) || !known.iter().any(|&it| it) {
        return;
    }
    let around = |i: usize, visit: &mut dyn FnMut(usize)| {
        let (x, y) = (i % w, i / w);
        for ny in y.saturating_sub(1)..=(y + 1).min(h - 1) {
            for nx in x.saturating_sub(1)..=(x + 1).min(w - 1) {
                if nx != x || ny != y {
                    visit(ny * w + nx);
                }
            }
        }
    };
    let mut queued = known.clone();
    let mut edge = Vec::new();
    for i in 0..known.len() {
        if !known[i] {
            let mut near = false;
            around(i, &mut |j| near |= known[j]);
            if near {
                queued[i] = true;
                edge.push(i);
            }
        }
    }
    let mut colours = Vec::new();
    // Wider than the reach of the picture filters and of the texture filter in the game.
    for _ in 0..24 {
        colours.clear();
        for &i in &edge {
            let (mut sum, mut n) = ([0u32; 3], 0u32);
            around(i, &mut |j| {
                if known[j] {
                    let c = image.px[j].to_le_bytes();
                    for k in 0..3 {
                        sum[k] += c[k] as u32;
                    }
                    n += 1;
                }
            });
            let c = sum.map(|s| ((s + n / 2) / n.max(1)) as u8);
            colours.push(u32::from_le_bytes([c[0], c[1], c[2], 0]) | image.px[i] & 0xff00_0000);
        }
        for (&i, &c) in edge.iter().zip(&colours) {
            image.px[i] = c;
            known[i] = true;
        }
        let mut next = Vec::new();
        for &i in &edge {
            around(i, &mut |j| {
                if !queued[j] {
                    queued[j] = true;
                    next.push(j);
                }
            });
        }
        if next.is_empty() {
            break;
        }
        edge = next;
    }
    for (p, known) in image.px.iter_mut().zip(known) {
        if !known {
            *p &= 0xff00_0000;
        }
    }
}

/// Back to the convention the material expects. The only place where alpha meets the colours again.
pub fn restore(image: &mut Image, premultiplied: bool) {
    if !premultiplied {
        return;
    }
    let bands: Vec<_> = image.px.chunks_mut(image.w * 64).collect();
    each(bands, threads(6), || (), |_, band| {
        for p in band {
            let [b, g, r, a] = p.to_le_bytes();
            let c = |v: u8| ((v as u32 * a as u32 + 127) / 255) as u8;
            *p = u32::from_le_bytes([c(b), c(g), c(r), a]);
        }
        true
    });
}

struct Weights {
    first: Vec<usize>,
    count: usize,
    values: Vec<f32>,
}

/// Lanczos with three lobes, widened when shrinking so that no line falls between two samples.
fn weights(from: usize, to: usize) -> Weights {
    let ratio = from as f32 / to as f32;
    let scale = ratio.max(1.0);
    let reach = 3.0 * scale;
    let count = ((reach * 2.0).ceil() as usize + 1).min(from);
    let mut result = Weights { first: Vec::with_capacity(to), count, values: vec![0.0; to * count] };
    let sinc = |x: f32| if x.abs() < 1e-6 { 1.0 } else { (x * std::f32::consts::PI).sin() / (x * std::f32::consts::PI) };
    for (i, values) in result.values.chunks_exact_mut(count).enumerate() {
        let centre = (i as f32 + 0.5) * ratio - 0.5;
        let first = ((centre - reach).ceil().max(0.0) as usize).min(from - count);
        let mut sum = 0.0;
        for (k, value) in values.iter_mut().enumerate() {
            let x = ((first + k) as f32 - centre) / scale;
            *value = if x.abs() < 3.0 { sinc(x) * sinc(x / 3.0) } else { 0.0 };
            sum += *value;
        }
        values.iter_mut().for_each(|v| *v /= sum);
        result.first.push(first);
    }
    result
}

pub fn resize(image: &Image, w: usize, h: usize) -> Image {
    if w == image.w && h == image.h {
        return Image { w, h, px: image.px.clone() };
    }
    let across = weights(image.w, w);
    let down = weights(image.h, h);
    // Rows first: whole lines are then summed, which is fast for any number of them.
    let mut wide = vec![0u32; w * image.h];
    let lines: Vec<_> = wide.chunks_mut(w * 16).enumerate().collect();
    each(lines, threads(8), || (), |_, (index, band)| {
        for (i, line) in band.chunks_mut(w).enumerate() {
            let source = &image.px[(index * 16 + i) * image.w..][..image.w];
            for (x, p) in line.iter_mut().enumerate() {
                let mut sum = [0f32; 4];
                let taps = &across.values[x * across.count..][..across.count];
                for (q, &k) in source[across.first[x]..].iter().zip(taps) {
                    let c = q.to_le_bytes();
                    for j in 0..4 {
                        sum[j] += c[j] as f32 * k;
                    }
                }
                *p = u32::from_le_bytes(sum.map(|v| (v + 0.5).clamp(0.0, 255.0) as u8));
            }
        }
        true
    });
    let mut px = vec![0u32; w * h];
    let lines: Vec<_> = px.chunks_mut(w * 16).enumerate().collect();
    each(lines, threads(8), || vec![0f32; w * 4], |sums, (index, band)| {
        for (i, line) in band.chunks_mut(w).enumerate() {
            let y = index * 16 + i;
            sums.fill(0.0);
            for (k, &weight) in down.values[y * down.count..][..down.count].iter().enumerate() {
                if weight == 0.0 {
                    continue;
                }
                let source = &wide[(down.first[y] + k) * w..][..w];
                for (sum, q) in sums.chunks_exact_mut(4).zip(source) {
                    let c = q.to_le_bytes();
                    for j in 0..4 {
                        sum[j] += c[j] as f32 * weight;
                    }
                }
            }
            for (p, sum) in line.iter_mut().zip(sums.chunks_exact(4)) {
                *p = u32::from_le_bytes([0, 1, 2, 3].map(|j| (sum[j] + 0.5).clamp(0.0, 255.0) as u8));
            }
        }
        true
    });
    Image { w, h, px }
}

//! LZ4 blocks of UnityFS and the game's own variant of them. Blocks are
//! independent, so a file is packed, checked and unpacked by several threads.
use crate::work::{each, threads};

fn length(input: &[u8], at: &mut usize, nibble: u8) -> Option<usize> {
    let mut size = nibble as usize;
    if nibble == 15 {
        loop {
            let more = *input.get(*at)?;
            *at += 1;
            size = size.checked_add(more.into())?;
            if more < 255 {
                break;
            }
        }
    }
    Some(size)
}

pub fn decode(input: &[u8], out: &mut [u8], ak: bool) -> Option<()> {
    let (mut ip, mut op) = (0usize, 0usize);
    while ip < input.len() {
        let token = if ak { input[ip].rotate_left(4) } else { input[ip] };
        ip += 1;
        let literal = length(input, &mut ip, token >> 4)?;
        out.get_mut(op..op + literal)?.copy_from_slice(input.get(ip..ip + literal)?);
        ip += literal;
        op += literal;
        if ip == input.len() {
            break;
        }
        let pair = input.get(ip..ip + 2)?.try_into().ok()?;
        ip += 2;
        let offset = if ak { u16::from_be_bytes(pair) } else { u16::from_le_bytes(pair) } as usize;
        let size = length(input, &mut ip, token & 15)? + 4;
        if offset == 0 || offset > op || size > out.len() - op {
            return None;
        }
        let start = op - offset;
        // Overlapping runs repeat the bytes just written. Double the
        // available run instead of moving one byte at a time.
        let mut remaining = size;
        while remaining > 0 {
            let n = remaining.min(op - start);
            out.copy_within(start..start + n, op);
            op += n;
            remaining -= n;
        }
    }
    (op == out.len()).then_some(())
}

/// One compressed or stored block of an archive and where it belongs.
pub struct Block<'a> {
    pub packed: &'a [u8],
    pub out: &'a mut [u8],
    /// 0 stored, 1 LZ4, 2 the game's variant
    pub kind: i32,
}

pub fn unpack(blocks: Vec<Block>) -> bool {
    each(blocks, threads(4), || (), |_, block| match block.kind {
        0 => {
            let same = block.packed.len() == block.out.len();
            if same {
                block.out.copy_from_slice(block.packed);
            }
            same
        }
        kind => decode(block.packed, block.out, kind == 2).is_some(),
    })
}

fn word(bytes: &[u8], at: usize) -> u32 {
    u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap())
}

fn hash(value: u32) -> usize {
    (value.wrapping_mul(0x9e37_79b1) >> 16) as usize
}

fn extra(out: &mut Vec<u8>, size: usize) {
    if size >= 15 {
        let rest = size - 15;
        out.resize(out.len() + rest / 255, 255);
        out.push((rest % 255) as u8);
    }
}

fn literals(out: &mut Vec<u8>, bytes: &[u8], match_code: usize) {
    out.push(((bytes.len().min(15) << 4) | match_code.min(15)) as u8);
    extra(out, bytes.len());
    out.extend_from_slice(bytes);
}

/// The same greedy matches, skip distances and final literals as the portable Kotlin writer.
fn encode(src: &[u8], table: &mut [u32], out: &mut Vec<u8>) {
    out.clear();
    table.fill(u32::MAX);
    let limit = src.len().saturating_sub(12);
    let (mut ip, mut anchor, mut misses) = (0, 0, 0);
    while ip < limit {
        let key = word(src, ip);
        let prev = std::mem::replace(&mut table[hash(key)], ip as u32) as usize;
        if prev >= ip || ip - prev > 65535 || word(src, prev) != key {
            ip += 1 + (misses >> 6);
            misses += 1;
            continue;
        }
        misses = 0;
        let distance = ip - prev;
        let mut start = ip;
        while start > anchor && start > distance && src[start - 1] == src[start - distance - 1] {
            start -= 1;
        }
        ip += 4;
        while ip + 8 <= src.len() - 5 && src[ip..ip + 8] == src[ip - distance..ip - distance + 8] {
            ip += 8;
        }
        while ip < src.len() - 5 && src[ip] == src[ip - distance] {
            ip += 1;
        }
        let code = ip - start - 4;
        literals(out, &src[anchor..start], code);
        out.extend_from_slice(&(distance as u16).to_le_bytes());
        extra(out, code);
        anchor = ip;
        if ip - 2 < limit {
            table[hash(word(src, ip - 2))] = (ip - 2) as u32;
        }
    }
    literals(out, &src[anchor..], 0);
}

#[derive(Default)]
struct Encoder {
    joined: Vec<u8>,
    table: Vec<u32>,
    packed: Vec<u8>,
    check: Vec<u8>,
}

/// Packs `pieces`, laid end to end and cut every `block` bytes. An empty result keeps its block as
/// it is. Each packed block is unpacked again and compared before anything is written.
pub fn pack(pieces: &[&[u8]], block: usize) -> Option<Vec<Vec<u8>>> {
    let total: usize = pieces.iter().map(|it| it.len()).sum();
    let mut starts = Vec::with_capacity(pieces.len());
    let mut at = 0;
    for piece in pieces {
        starts.push(at);
        at += piece.len();
    }
    let mut results = vec![Vec::new(); total.div_ceil(block)];
    let ok = each(
        results.iter_mut().enumerate().collect(),
        threads(4),
        || Encoder { table: vec![0; 1 << 16], ..Default::default() },
        |work, (index, result)| {
            let (from, to) = (index * block, ((index + 1) * block).min(total));
            let mut piece = starts.partition_point(|&it| it <= from) - 1;
            // An empty piece starts where its neighbour does.
            while starts[piece] + pieces[piece].len() <= from {
                piece += 1;
            }
            let inside = from - starts[piece];
            let source = if pieces[piece].len() - inside >= to - from {
                &pieces[piece][inside..][..to - from]
            } else {
                work.joined.clear();
                let (mut piece, mut inside) = (piece, inside);
                while work.joined.len() < to - from {
                    let rest = &pieces[piece][inside..];
                    work.joined.extend_from_slice(&rest[..rest.len().min(to - from - work.joined.len())]);
                    piece += 1;
                    inside = 0;
                }
                &work.joined
            };
            encode(source, &mut work.table, &mut work.packed);
            if work.packed.len() >= source.len() {
                return true;
            }
            work.check.resize(source.len(), 0);
            if decode(&work.packed, &mut work.check, false).is_none() || work.check != source {
                return false;
            }
            *result = work.packed.as_slice().into();
            true
        },
    );
    ok.then_some(results)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn both_block_layouts_and_overlap() {
        for (bytes, ak) in [([0x24, 65, 66, 2, 0], false), ([0x42, 65, 66, 0, 2], true)] {
            let mut out = [0; 10];
            assert_eq!(decode(&bytes, &mut out, ak), Some(()));
            assert_eq!(&out, b"ABABABABAB");
            for n in 0..bytes.len() {
                assert_eq!(decode(&bytes[..n], &mut out, ak), None);
            }
        }
        assert!(decode(&[0, 0, 0], &mut [0; 4], false).is_none());
        assert!(decode(&[0x10, 1, 1, 0], &mut [0; 2], false).is_none());
    }

    #[test]
    fn blocks_cross_pieces() {
        let whole: Vec<u8> = (0..300_000u32).map(|i| (i / 7 % 251) as u8).collect();
        let pieces: Vec<&[u8]> = vec![&whole[..5], &[], &whole[5..140_000], &whole[140_000..]];
        let packed = pack(&pieces, 1 << 17).unwrap();
        let mut out = Vec::new();
        for (i, block) in packed.iter().enumerate() {
            let source = &whole[i << 17..whole.len().min((i + 1) << 17)];
            let mut data = vec![0; source.len()];
            decode(block, &mut data, false).unwrap();
            out.extend(data);
        }
        assert_eq!(out, whole);
    }
}

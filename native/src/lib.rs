//! The heavy loops of AMR: Unity's block coding, texture formats and the pixels
//! around the enlargement of artwork. Java owns every array and every picture
//! handle. No files, Android services or callbacks cross this border.
use java::{call, Bytes, Env, Words};
use jni_sys::{
    jboolean, jbyteArray, jfloat, jint, jintArray, jlong, jobject, jobjectArray, jstring, JNI_ABORT,
};
use pixels::{Image, Texture};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr::null_mut;
use std::slice;

mod archive;
mod astc;
mod compare;
mod hd;
mod java;
mod lz4;
mod pixels;
mod upscale;
mod work;

/// What Java gets instead of a result.
trait Nothing {
    const NOTHING: Self;
}
impl Nothing for () {
    const NOTHING: Self = ();
}
impl Nothing for jboolean {
    const NOTHING: Self = 0;
}
impl Nothing for jlong {
    const NOTHING: Self = 0;
}
impl<T> Nothing for *mut T {
    const NOTHING: Self = null_mut();
}

/// Files of other people end up here. One that breaks an assumption costs its own result, never the app.
fn guard<R: Nothing>(action: impl FnOnce() -> R) -> R {
    catch_unwind(AssertUnwindSafe(action)).unwrap_or(R::NOTHING)
}

/// # Safety
/// Called with JVM-owned byte arrays and a fresh output.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_decodeBlock(
    env: Env, _: jobject, src: jbyteArray, offset: jint, size: jint, dest: jbyteArray, ak: jboolean,
) -> jboolean {
    guard(|| {
        if src.is_null() || dest.is_null() || offset < 0 || size <= 0 {
            return 0;
        }
        let n = call!(env, GetArrayLength, src);
        if size > n || offset > n - size {
            return 0;
        }
        let target = call!(env, GetArrayLength, dest) as usize;
        // File readers reuse a block-sized input buffer. For these small blocks
        // borrow both arrays only for the allocation-free decode. Never pin a
        // whole bundle or hold up the collector during a large-block decode.
        const BLOCK: usize = 256 * 1024;
        if target <= BLOCK && n as usize <= BLOCK && call!(env, IsSameObject, src, dest) == 0 {
            let input = call!(env, GetPrimitiveArrayCritical, src, null_mut());
            if input.is_null() {
                return 0;
            }
            let output = call!(env, GetPrimitiveArrayCritical, dest, null_mut());
            if output.is_null() {
                call!(env, ReleasePrimitiveArrayCritical, src, input, JNI_ABORT);
                return 0;
            }
            // Both have to be let go of whatever happens: the collector waits for it.
            let ok = guard(|| {
                lz4::decode(
                    slice::from_raw_parts(input.cast::<u8>().add(offset as usize), size as usize),
                    slice::from_raw_parts_mut(output.cast(), target),
                    ak != 0,
                )
                .is_some() as jboolean
            }) != 0;
            call!(env, ReleasePrimitiveArrayCritical, dest, output, if ok { 0 } else { JNI_ABORT });
            call!(env, ReleasePrimitiveArrayCritical, src, input, JNI_ABORT);
            return ok as jboolean;
        }
        // A single block can sit inside a very large bundle. Copy just the block,
        // never request the entire input array from the VM.
        let mut input = vec![0u8; size as usize];
        call!(env, GetByteArrayRegion, src, offset, size, input.as_mut_ptr().cast());
        if call!(env, ExceptionCheck) != 0 {
            return 0;
        }
        let Some(mut out) = Bytes::bytes(env, dest, true) else { return 0 };
        lz4::decode(&input, &mut out, ak != 0).is_some() as jboolean
    })
}

/// Unpacks neighbouring blocks into one file. `table` holds five numbers a block:
/// source offset, packed size, target offset, size and kind.
///
/// # Safety
/// Called with JVM-owned arrays, `dest` distinct from `src`.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_decodeBlocks(
    env: Env, _: jobject, src: jbyteArray, dest: jbyteArray, table: jintArray,
) -> jboolean {
    guard(|| {
        let (Some(input), Some(mut out), Some(table)) =
            (Bytes::bytes(env, src, false), Bytes::bytes(env, dest, true), Words::words(env, table, false))
        else {
            return 0;
        };
        let mut blocks = Vec::with_capacity(table.len() / 5);
        let mut rest: &mut [u8] = &mut out;
        let mut at = 0usize;
        for row in table.chunks_exact(5) {
            let [from, packed, to, size, kind] = [0, 1, 2, 3, 4].map(|i| row[i] as usize);
            let Some(packed) = input.get(from..from.saturating_add(packed)) else { return 0 };
            if to != at && to < at || to - at > rest.len() || size > rest.len() - (to - at) {
                return 0;
            }
            let (block, tail) = std::mem::take(&mut rest).split_at_mut(to - at).1.split_at_mut(size);
            rest = tail;
            at = to + size;
            blocks.push(lz4::Block { packed, out: block, kind: kind as i32 });
        }
        lz4::unpack(blocks) as jboolean
    })
}

/// Packs the spans of `sources`, laid end to end. `sizes` receives the packed size of every block,
/// zero for one to keep as it is. The packed blocks follow each other in the result.
///
/// # Safety
/// Called with JVM-owned arrays. `spans` holds an offset and a size for each source.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_compressBlocks(
    env: Env, _: jobject, sources: jobjectArray, spans: jintArray, block: jint, sizes: jintArray,
) -> jbyteArray {
    guard(|| {
        let (Some(spans), Some(mut sizes)) = (Words::words(env, spans, false), Words::words(env, sizes, true)) else {
            return null_mut();
        };
        let count = call!(env, GetArrayLength, sources) as usize;
        if spans.len() != count * 2 || block <= 0 || block > 1 << 17 {
            return null_mut();
        }
        let mut arrays = Vec::with_capacity(count);
        for i in 0..count {
            let array = call!(env, GetObjectArrayElement, sources, i as jint);
            let Some(bytes) = Bytes::bytes(env, array, false) else { return null_mut() };
            arrays.push(bytes);
        }
        let mut pieces = Vec::with_capacity(count);
        for (array, span) in arrays.iter().zip(spans.chunks_exact(2)) {
            let (offset, size) = (span[0] as usize, span[1] as usize);
            let Some(piece) = array.get(offset..offset.saturating_add(size)) else { return null_mut() };
            pieces.push(piece);
        }
        let Some(packed) = lz4::pack(&pieces, block as usize) else { return null_mut() };
        if packed.len() != sizes.len() {
            return null_mut();
        }
        let result = call!(env, NewByteArray, packed.iter().map(|it| it.len()).sum::<usize>() as jint);
        if result.is_null() {
            return null_mut();
        }
        let mut at = 0;
        for (size, data) in sizes.iter_mut().zip(&packed) {
            *size = data.len() as u32;
            call!(env, SetByteArrayRegion, result, at, data.len() as jint, data.as_ptr().cast());
            at += data.len() as jint;
        }
        result
    })
}

/// The payload `info` describes: its offset, size, width, height and format.
unsafe fn payload(env: Env, array: jbyteArray, info: &[u32]) -> Option<Vec<u8>> {
    java::span(env, array, info[0] as usize, info[1] as usize)
}

fn texture<'a>(data: &'a Option<Vec<u8>>, info: &[u32]) -> Option<Texture<'a>> {
    let texture = Texture { data: data.as_ref()?, w: info[2] as usize, h: info[3] as usize, format: info[4] as i32 };
    texture.check().map(|_| texture)
}

/// `info` holds the offset, size, width, height and format of the payload.
///
/// # Safety
/// Called with JVM-owned arrays, `out` distinct from `src`.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_readTexture(
    env: Env, _: jobject, src: jbyteArray, info: jintArray, width: jint, step: jint, out: jintArray,
) -> jboolean {
    guard(|| {
        let (Some(info), Some(mut out)) = (Words::words(env, info, false), Words::words(env, out, true)) else {
            return 0;
        };
        if info.len() < 5 || width <= 0 || step < 0 {
            return 0;
        }
        let data = payload(env, src, &info);
        let Some(texture) = texture(&data, &info) else { return 0 };
        texture.read(width as usize, step as usize, &mut out) as jboolean
    })
}

/// # Safety
/// Called with a private ARGB copy of the colour texture and a separate mask.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_applyMask(
    env: Env, _: jobject, dest: jintArray, mask: jintArray, width: jint, mask_width: jint,
) -> jboolean {
    guard(|| {
        if dest.is_null() || mask.is_null() || call!(env, IsSameObject, dest, mask) != 0 {
            return 0;
        }
        let (Some(mut out), Some(mask)) = (Words::words(env, dest, true), Words::words(env, mask, false)) else {
            return 0;
        };
        let (w, m) = (width as usize, mask_width as usize);
        if width <= 0 || mask_width <= 0 || out.is_empty() || mask.is_empty() || out.len() % w != 0 || mask.len() % m != 0 {
            return 0;
        }
        pixels::cover(&mut out, w, &mask, m);
        1
    })
}

/// # Safety
/// Called with a JVM-owned ARGB array.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_looksPremultiplied(
    env: Env, _: jobject, src: jintArray,
) -> jboolean {
    guard(|| {
        Words::words(env, src, false).is_some_and(|it| pixels::premultiplied(&it)) as jboolean
    })
}

/// # Safety
/// `cells` is as large as the reduced picture and `found` takes four numbers.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_differences(
    env: Env, _: jobject, a: jintArray, aw: jint, a_pma: jboolean, b: jintArray, bw: jint, b_pma: jboolean,
    stride: jint, cells: jbyteArray, found: jintArray,
) -> jboolean {
    guard(|| {
        let (Some(a), Some(b)) = (Words::words(env, a, false), Words::words(env, b, false)) else { return 0 };
        let (Some(mut cells), Some(mut found)) = (Bytes::bytes(env, cells, true), Words::words(env, found, true)) else {
            return 0;
        };
        if aw <= 0 || bw <= 0 || stride <= 0 || found.len() < 3 {
            return 0;
        }
        let first = compare::Side { px: &a, w: aw as usize, premultiplied: a_pma != 0 };
        let second = compare::Side { px: &b, w: bw as usize, premultiplied: b_pma != 0 };
        let Some(result) = compare::differences(&first, &second, stride as usize, &mut cells) else { return 0 };
        found[..3].copy_from_slice(&result);
        1
    })
}

// ---- pictures outside the Java heap -------------------------------------------------------------

fn handle(image: Image) -> jlong {
    Box::into_raw(Box::new(image)) as jlong
}

unsafe fn picture<'a>(handle: jlong) -> &'a mut Image {
    &mut *(handle as *mut Image)
}

/// Reads a page with its separate mask. `info` holds five numbers for the colour texture, then five
/// for the mask. With `spare` the mask only counts where the colour texture has no alpha itself.
///
/// # Safety
/// Called with JVM-owned arrays. The result belongs to a Raster, zero when a format is unknown.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterRead(
    env: Env, _: jobject, colour: jbyteArray, mask: jbyteArray, info: jintArray, step: jint, spare: jboolean,
) -> jlong {
    guard(|| {
        let Some(info) = Words::words(env, info, false) else { return 0 };
        if info.len() < 10 || step <= 0 {
            return 0;
        }
        let has_mask = !mask.is_null();
        let (colour, mask) = (payload(env, colour, &info), payload(env, mask, &info[5..]));
        let read = |texture: Texture| {
            let step = step as usize;
            let (w, h) = ((texture.w / step).max(1), (texture.h / step).max(1));
            let mut px = vec![0; w * h];
            texture.read(w, step, &mut px).then_some(Image { w, h, px })
        };
        let Some(mut image) = texture(&colour, &info).and_then(&read) else { return 0 };
        if has_mask && !(spare != 0 && image.px.iter().any(|&p| p >> 24 != 255)) {
            let Some(coverage) = texture(&mask, &info[5..]).and_then(&read) else { return 0 };
            pixels::cover(&mut image.px, image.w, &coverage.px, coverage.w);
        }
        handle(image)
    })
}

/// # Safety
/// Called with a JVM-owned ARGB array.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterOf(
    env: Env, _: jobject, src: jintArray, width: jint,
) -> jlong {
    guard(|| {
        let Some(px) = Words::words(env, src, false) else { return 0 };
        if width <= 0 || px.is_empty() || px.len() % width as usize != 0 {
            return 0;
        }
        handle(Image { w: width as usize, h: px.len() / width as usize, px: px.to_vec() })
    })
}

/// An empty picture for another library to fill, zero when it does not fit in memory.
///
/// # Safety
/// The sizes are checked here.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterNew(
    _: Env, _: jobject, w: jint, h: jint,
) -> jlong {
    guard(|| {
        let sides = 1..=2 * pixels::MAX_SIDE as jint;
        if !sides.contains(&w) || !sides.contains(&h) {
            return 0;
        }
        let size = w as usize * h as usize;
        let mut px = Vec::new();
        if px.try_reserve_exact(size).is_err() {
            return 0;
        }
        px.resize(size, 0);
        handle(Image { w: w as usize, h: h as usize, px })
    })
}

/// # Safety
/// The buffer must not outlive the picture.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterBuffer(
    env: Env, _: jobject, image: jlong,
) -> jobject {
    guard(|| {
        let px = &mut picture(image).px;
        call!(env, NewDirectByteBuffer, px.as_mut_ptr().cast(), px.len() as jlong * 4)
    })
}

/// # Safety
/// Called once for a picture, by its owner.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterFree(
    _: Env, _: jobject, image: jlong,
) {
    guard(|| {
        drop(Box::from_raw(image as *mut Image));
    })
}

/// # Safety
/// `image` is a live picture.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterPremultiplied(
    _: Env, _: jobject, image: jlong,
) -> jboolean {
    guard(|| {
        pixels::premultiplied(&picture(image).px) as jboolean
    })
}

/// # Safety
/// `image` and `other` are live pictures.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterEquals(
    _: Env, _: jobject, image: jlong, other: jlong,
) -> jboolean {
    guard(|| {
        let (a, b) = (picture(image), picture(other));
        (a.w == b.w && a.h == b.h && a.px == b.px) as jboolean
    })
}

/// # Safety
/// `image` is a live picture and the rectangle lies inside it.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterCrop(
    _: Env, _: jobject, image: jlong, x: jint, y: jint, w: jint, h: jint,
) -> jlong {
    guard(|| {
        let image = picture(image);
        let (x, y, w, h) = (x as usize, y as usize, w as usize, h as usize);
        if w == 0 || h == 0 || x.saturating_add(w) > image.w || y.saturating_add(h) > image.h {
            return 0;
        }
        let mut px = Vec::with_capacity(w * h);
        for row in image.px[y * image.w..].chunks(image.w).take(h) {
            px.extend_from_slice(&row[x..x + w]);
        }
        handle(Image { w, h, px })
    })
}

/// # Safety
/// `image` is a live picture.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterResize(
    _: Env, _: jobject, image: jlong, w: jint, h: jint,
) -> jlong {
    guard(|| {
        if !(1..=2 * pixels::MAX_SIDE as jint).contains(&w) || !(1..=2 * pixels::MAX_SIDE as jint).contains(&h) {
            return 0;
        }
        handle(hd::resize(picture(image), w as usize, h as usize))
    })
}

/// # Safety
/// `image` is a live picture.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterPrepare(
    _: Env, _: jobject, image: jlong, premultiplied: jboolean,
) {
    guard(|| {
        hd::prepare(picture(image), premultiplied != 0)
    })
}

/// # Safety
/// `image` is a live picture.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterRestore(
    _: Env, _: jobject, image: jlong, premultiplied: jboolean,
) {
    guard(|| {
        hd::restore(picture(image), premultiplied != 0)
    })
}

/// # Safety
/// `image` is a live picture. Its pixels are R, G, B, A bytes afterwards, ready for a bitmap.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterToBitmap(
    _: Env, _: jobject, image: jlong, premultiplied: jboolean,
) {
    guard(|| {
        pixels::to_bitmap(&mut picture(image).px, premultiplied != 0)
    })
}

/// # Safety
/// `image` is a live picture and `out` has room for it.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterCopy(
    env: Env, _: jobject, image: jlong, out: jintArray,
) -> jboolean {
    guard(|| {
        let px = &picture(image).px;
        if out.is_null() || call!(env, GetArrayLength, out) as usize != px.len() {
            return 0;
        }
        call!(env, SetIntArrayRegion, out, 0, px.len() as jint, px.as_ptr().cast());
        1
    })
}

/// Bottom row first, as Unity stores mip 0. With a `mask` block size the coverage becomes a second,
/// grey texture and the colours stay opaque.
///
/// # Safety
/// `image` is a live picture.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_rasterEncode(
    env: Env, _: jobject, image: jlong, block: jint, mask: jint, effort: jfloat,
) -> jobjectArray {
    guard(|| {
        let image = picture(image);
        let encode = |block: jint, kind| {
            astc::encode(image.w, image.h, block as usize, effort, kind, |first, out| {
                for (i, row) in out.chunks_exact_mut(image.w).enumerate() {
                    row.copy_from_slice(&image.px[(image.h - 1 - first - i) * image.w..][..image.w]);
                }
            })
        };
        let blocks = 4..=12;
        if !blocks.contains(&block) || mask != 0 && !blocks.contains(&mask) {
            return null_mut();
        }
        let split = mask != 0;
        let Some(colour) = encode(block, if split { astc::Kind::Opaque } else { astc::Kind::Colour }) else {
            return null_mut();
        };
        let coverage = if split {
            let Some(grey) = encode(mask, astc::Kind::Coverage) else { return null_mut() };
            Some(grey)
        } else {
            None
        };
        java::new_array(env, &[Some(colour), coverage])
    })
}

// ---- the enlarger -------------------------------------------------------------------------------

unsafe fn text(env: Env, value: jstring) -> Option<String> {
    if value.is_null() {
        return None;
    }
    let chars = call!(env, GetStringUTFChars, value, null_mut());
    if chars.is_null() {
        return None;
    }
    let text = std::ffi::CStr::from_ptr(chars).to_string_lossy().into_owned();
    call!(env, ReleaseStringUTFChars, value, chars);
    Some(text)
}

unsafe fn fail(env: Env, message: &str) {
    let class = call!(env, FindClass, c"java/io/IOException".as_ptr());
    if !class.is_null() {
        let message = std::ffi::CString::new(message.replace('\0', "")).unwrap_or_default();
        call!(env, ThrowNew, class, message.as_ptr());
    }
}

/// # Safety
/// Called with live strings. Throws an IOException when the library or a device is missing.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_upscalerOpen(
    env: Env, _: jobject, library: jstring, models: jstring, cache: jstring, device: jint, memory: jint,
) -> jlong {
    guard(|| {
        let (Some(library), Some(models)) = (text(env, library), text(env, models)) else { return 0 };
        match upscale::Upscaler::open(&library, &models, text(env, cache).as_deref(), device, memory) {
            Ok(made) => Box::into_raw(Box::new(made)) as jlong,
            Err(reason) => {
                fail(env, &reason);
                0
            }
        }
    })
}

/// `control` is a direct buffer of four ints: done, total, stop, wait. False when it was stopped.
///
/// # Safety
/// Called with a live upscaler, two live pictures and a buffer that outlives the call.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_upscalerRun(
    env: Env, _: jobject, upscaler: jlong, source: jlong, target: jlong, mode: jint, premultiplied: jboolean,
    regions: jintArray, control: jobject,
) -> jboolean {
    guard(|| {
        let shared = call!(env, GetDirectBufferAddress, control);
        let Some(regions) = Words::words(env, regions, false) else { return 0 };
        if shared.is_null() || call!(env, GetDirectBufferCapacity, control) < 16 || regions.len() % 4 != 0 {
            fail(env, "Bad arguments");
            return 0;
        }
        let rects = slice::from_raw_parts(regions.as_ptr().cast::<upscale::Rect>(), regions.len() / 4);
        let upscaler = &*(upscaler as *const upscale::Upscaler);
        match upscaler.enlarge(picture(source), picture(target), mode, premultiplied != 0, rects, &*shared.cast()) {
            Ok(complete) => complete as jboolean,
            Err(reason) => {
                drop(regions);
                fail(env, &reason);
                0
            }
        }
    })
}

/// # Safety
/// Called with a live upscaler.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_upscalerInfo(
    env: Env, _: jobject, upscaler: jlong,
) -> jstring {
    guard(|| {
        let text = std::ffi::CString::new((*(upscaler as *const upscale::Upscaler)).describe()).unwrap_or_default();
        call!(env, NewStringUTF, text.as_ptr())
    })
}

/// # Safety
/// Called once for an upscaler, by its owner.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeKernels_upscalerClose(_: Env, _: jobject, upscaler: jlong) {
    guard(|| {
        drop(Box::from_raw(upscaler as *mut upscale::Upscaler));
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bc_clips_partial_blocks_and_flips_rows() {
        let mut data = [0u8; 16];
        data[0] = 20;
        data[8] = 90;
        let mut out = [0u32; 5];
        let page = |data, format| Texture { data, w: 1, h: 5, format };
        assert!(page(&data, 26).read(1, 1, &mut out));
        assert_eq!(out.map(|p| p >> 16 & 255), [90, 20, 20, 20, 20]);
        assert!(!page(&data, 25).read(1, 1, &mut out));
        assert!(Texture { data: &[0; 16], w: 4, h: 4, format: 25 }.read(4, 1, &mut [0; 16]));
    }

    #[test]
    fn a_broken_assumption_costs_only_its_result() {
        assert_eq!(guard(|| -> jboolean { panic!("test") }), 0);
        assert!(guard(|| -> jobject { work::each(vec![1, 2, 3], 2, || (), |_, n| n != 2 || panic!("test")); null_mut() }).is_null());
        // The next page is read as if nothing had happened.
        assert!(Texture { data: &[0; 16], w: 4, h: 4, format: 48 }.read(4, 1, &mut [0; 16]));
    }

    #[test]
    fn preserves_colour_when_resampling_red_mask() {
        let mut p = [0x123456; 6];
        pixels::cover(&mut p, 3, &[0, 0x550000, 0xaa0000], 3);
        assert_eq!(&p[..3], &[0x123456, 0x55123456, 0xaa123456]);
        assert_eq!(&p[..3], &p[3..]);
    }
}

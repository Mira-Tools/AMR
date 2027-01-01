//! 7z archives and xz, zstd and raw LZMA streams, read from a descriptor or a file in place.
//! Nothing here keeps a Java object: files are written by path, and progress goes through one
//! listener whose methods are called on the calling thread.
use jni_sys::{
    jbyteArray, jint, jlong, jlongArray, jmethodID, jobject, jobjectArray, jstring,
    jvalue, JNIEnv,
};
use lzma_rust2::{LzmaReader, XzReader};
use sevenz_rust2::{ArchiveReader, Error, Password};
use std::ffi::CString;
use std::fs::File;
use std::io::{self, Cursor, Read, Seek, SeekFrom, Write};
use std::mem::ManuallyDrop;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr::null_mut;

const BUFFER: usize = 256 * 1024;

/// A run of bytes of one file. A descriptor stays the caller's; a path is opened here.
struct Part {
    file: ManuallyDrop<File>,
    owned: bool,
    start: u64,
    size: u64,
}

impl Drop for Part {
    fn drop(&mut self) {
        if self.owned {
            unsafe { ManuallyDrop::drop(&mut self.file) }
        }
    }
}

/// Parts read one after another as one file, optionally combined with a repeating key. Decoders
/// ask for single bytes and seek before each of them, so the last block read is kept.
pub struct Source {
    parts: Vec<Part>,
    key: Vec<u8>,
    size: u64,
    position: u64,
    block: Vec<u8>,
    block_start: u64,
}

#[cfg(unix)]
fn read_at(file: &File, buffer: &mut [u8], offset: u64) -> io::Result<usize> {
    std::os::unix::fs::FileExt::read_at(file, buffer, offset)
}

#[cfg(windows)]
fn read_at(file: &File, buffer: &mut [u8], offset: u64) -> io::Result<usize> {
    std::os::windows::fs::FileExt::seek_read(file, buffer, offset)
}

#[cfg(unix)]
fn descriptor(number: i32) -> io::Result<File> {
    use std::os::fd::FromRawFd;
    Ok(unsafe { File::from_raw_fd(number) })
}

#[cfg(windows)]
fn descriptor(_: i32) -> io::Result<File> {
    Err(io::ErrorKind::Unsupported.into())
}

impl Source {
    fn open(names: &[String], spans: &[i64], key: Vec<u8>) -> io::Result<Self> {
        let mut parts = Vec::with_capacity(names.len());
        let mut size = 0u64;
        for (name, span) in names.iter().zip(spans.chunks_exact(2)) {
            let number = name.strip_prefix("fd:").and_then(|n| n.parse::<i32>().ok());
            let file = match number {
                Some(number) => descriptor(number)?,
                None => File::open(name)?,
            };
            let part = Part {
                file: ManuallyDrop::new(file),
                owned: number.is_none(),
                start: span[0] as u64,
                size: span[1] as u64,
            };
            size += part.size;
            parts.push(part);
        }
        Ok(Self {
            parts,
            key,
            size,
            position: 0,
            block: Vec::new(),
            block_start: 0,
        })
    }

    fn fetch(&self, position: u64, buffer: &mut [u8]) -> io::Result<usize> {
        let mut at = position;
        for part in &self.parts {
            if at >= part.size {
                at -= part.size;
                continue;
            }
            let wanted = buffer
                .len()
                .min(usize::try_from(part.size - at).unwrap_or(usize::MAX));
            let count = read_at(&part.file, &mut buffer[..wanted], part.start + at)?;
            if !self.key.is_empty() {
                let shift = (position % self.key.len() as u64) as usize;
                for (i, byte) in buffer[..count].iter_mut().enumerate() {
                    *byte ^= self.key[(shift + i) % self.key.len()];
                }
            }
            return Ok(count);
        }
        Ok(0)
    }
}

impl Read for Source {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        if buffer.len() >= BUFFER {
            let count = self.fetch(self.position, buffer)?;
            self.position += count as u64;
            return Ok(count);
        }
        let end = self.block_start + self.block.len() as u64;
        if !(self.block_start..end).contains(&self.position) {
            let mut block = std::mem::take(&mut self.block);
            block.resize(BUFFER, 0);
            let count = self.fetch(self.position, &mut block)?;
            block.truncate(count);
            self.block = block;
            self.block_start = self.position;
        }
        let rest = &self.block[(self.position - self.block_start) as usize..];
        let count = rest.len().min(buffer.len());
        buffer[..count].copy_from_slice(&rest[..count]);
        self.position += count as u64;
        Ok(count)
    }
}

impl Seek for Source {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        let position = match to {
            SeekFrom::Start(position) => Some(position),
            SeekFrom::End(offset) => self.size.checked_add_signed(offset),
            SeekFrom::Current(offset) => self.position.checked_add_signed(offset),
        };
        self.position = position.ok_or(io::ErrorKind::InvalidInput)?;
        Ok(self.position)
    }
}

// ---- JNI helpers ------------------------------------------------------------------------------

pub unsafe fn text(env: *mut JNIEnv, value: jstring) -> Option<String> {
    if value.is_null() {
        return None;
    }
    let j = &**env;
    let length = j.GetStringLength.unwrap()(env, value) as usize;
    let mut units = vec![0u16; length];
    j.GetStringRegion.unwrap()(env, value, 0, length as jint, units.as_mut_ptr());
    Some(String::from_utf16_lossy(&units))
}

pub unsafe fn string(env: *mut JNIEnv, value: &str) -> jstring {
    let units: Vec<u16> = value.encode_utf16().collect();
    (**env).NewString.unwrap()(env, units.as_ptr(), units.len() as jint)
}

pub unsafe fn bytes(env: *mut JNIEnv, value: jbyteArray) -> Vec<u8> {
    if value.is_null() {
        return Vec::new();
    }
    let j = &**env;
    let length = j.GetArrayLength.unwrap()(env, value);
    let mut out = vec![0u8; length as usize];
    j.GetByteArrayRegion.unwrap()(env, value, 0, length, out.as_mut_ptr().cast());
    out
}

unsafe fn source(
    env: *mut JNIEnv,
    names: jobjectArray,
    spans: jlongArray,
    key: jbyteArray,
) -> io::Result<Source> {
    let j = &**env;
    let count = j.GetArrayLength.unwrap()(env, names);
    let mut paths = Vec::with_capacity(count as usize);
    for i in 0..count {
        let name = j.GetObjectArrayElement.unwrap()(env, names, i);
        paths.push(text(env, name).unwrap_or_default());
        j.DeleteLocalRef.unwrap()(env, name);
    }
    let mut numbers = vec![0i64; j.GetArrayLength.unwrap()(env, spans) as usize];
    j.GetLongArrayRegion.unwrap()(
        env,
        spans,
        0,
        numbers.len() as jint,
        numbers.as_mut_ptr(),
    );
    Source::open(&paths, &numbers, bytes(env, key))
}

/// The three methods of `NativeArchives.Listener`.
struct Listener {
    env: *mut JNIEnv,
    target: jobject,
    list: jmethodID,
    entry: jmethodID,
    advance: jmethodID,
}

impl Listener {
    unsafe fn new(env: *mut JNIEnv, target: jobject) -> Option<Self> {
        let j = &**env;
        let class = j.GetObjectClass.unwrap()(env, target);
        let find = |name: &str, signature: &str| {
            let name = CString::new(name).unwrap();
            let signature = CString::new(signature).unwrap();
            j.GetMethodID.unwrap()(env, class, name.as_ptr(), signature.as_ptr())
        };
        let result = Self {
            env,
            target,
            list: find("list", "([Ljava/lang/String;[J)Z"),
            entry: find("entry", "(Ljava/lang/String;J)Ljava/lang/String;"),
            advance: find("advance", "(J)Z"),
        };
        (j.ExceptionCheck.unwrap()(env) == 0).then_some(result)
    }

    fn failed(&self) -> bool {
        unsafe { (**self.env).ExceptionCheck.unwrap()(self.env) != 0 }
    }

    fn list(&self, names: &[(&str, u64)]) -> bool {
        unsafe {
            let j = &**self.env;
            let name = CString::new("java/lang/String").unwrap();
            let class = j.FindClass.unwrap()(self.env, name.as_ptr());
            let array =
                j.NewObjectArray.unwrap()(self.env, names.len() as jint, class, null_mut());
            let sizes = j.NewLongArray.unwrap()(self.env, names.len() as jint);
            if array.is_null() || sizes.is_null() {
                return false;
            }
            for (i, (name, _)) in names.iter().enumerate() {
                let value = string(self.env, name);
                j.SetObjectArrayElement.unwrap()(self.env, array, i as jint, value);
                j.DeleteLocalRef.unwrap()(self.env, value);
            }
            let numbers: Vec<jlong> = names.iter().map(|(_, size)| *size as jlong).collect();
            j.SetLongArrayRegion.unwrap()(
                self.env,
                sizes,
                0,
                numbers.len() as jint,
                numbers.as_ptr(),
            );
            let arguments = [jvalue { l: array }, jvalue { l: sizes }];
            let more = j.CallBooleanMethodA.unwrap()(
                self.env,
                self.target,
                self.list,
                arguments.as_ptr(),
            );
            !self.failed() && more != 0
        }
    }

    /// Where the entry is written to; `None` leaves it out.
    fn entry(&self, name: &str, size: u64) -> Result<Option<String>, Error> {
        unsafe {
            let j = &**self.env;
            let label = string(self.env, name);
            let arguments = [jvalue { l: label }, jvalue { j: size as jlong }];
            let path = j.CallObjectMethodA.unwrap()(
                self.env,
                self.target,
                self.entry,
                arguments.as_ptr(),
            );
            if self.failed() {
                return Err(cancelled());
            }
            let result = text(self.env, path);
            j.DeleteLocalRef.unwrap()(self.env, path);
            j.DeleteLocalRef.unwrap()(self.env, label);
            Ok(result)
        }
    }

    /// Bytes written since the last call; `0` once an entry is complete and verified.
    fn advance(&self, count: u64) -> Result<(), Error> {
        unsafe {
            let arguments = [jvalue { j: count as jlong }];
            let more = (**self.env).CallBooleanMethodA.unwrap()(
                self.env,
                self.target,
                self.advance,
                arguments.as_ptr(),
            );
            if self.failed() || more == 0 {
                return Err(cancelled());
            }
            Ok(())
        }
    }
}

const CANCELLED: &str = "cancelled";

fn cancelled() -> Error {
    Error::Other(CANCELLED.into())
}

/// A stable word the caller understands, or `error: …` with what the library says.
fn describe(error: &Error) -> String {
    let word = match error {
        Error::PasswordRequired => "password",
        Error::MaybeBadPassword(_) => "wrong",
        Error::MaxMemLimited { .. } => "memory",
        Error::UnsupportedCompressionMethod(_) | Error::Unsupported(_) => "unsupported",
        Error::Other(text) if text == CANCELLED => CANCELLED,
        Error::Io(error, _) if full(error) => "space",
        _ => return format!("error: {error}"),
    };
    word.into()
}

fn full(error: &io::Error) -> bool {
    // ENOSPC and EDQUOT; ERROR_DISK_FULL on the host build.
    matches!(error.raw_os_error(), Some(28 | 122)) || cfg!(windows) && error.raw_os_error() == Some(112)
}

// ---- 7z ---------------------------------------------------------------------------------------

const LZMA2: &[u8] = &[0x21];
const AES: &[u8] = &[0x06, 0xF1, 0x07, 0x01];

/// How many threads may decode without going over `memory`. An LZMA2 stream can only be shared
/// between threads where the packer reset its dictionary, and each such unit is held in memory
/// as a whole: packed, unpacked and with a dictionary. The headers of the chunks give the sizes.
fn threads(reader: &mut ArchiveReader<Source>, memory: u64, wanted: u32, raw: &mut Source) -> u32 {
    let archive = reader.archive();
    let mut offset = 32 + archive.pack_pos();
    let mut largest = 0u64;
    let mut units = 0u32;
    let mut stream = 0;
    for block in &archive.blocks {
        let count = block.packed_streams().len();
        let Some(sizes) = archive.pack_sizes().get(stream..stream + count) else {
            return 1;
        };
        stream += count;
        let size: u64 = sizes.iter().sum();
        let first = block.ordered_coder_iter().next().map(|(_, coder)| coder);
        let shared = count == 1
            && first.is_some_and(|coder| coder.encoder_method_id() == LZMA2)
            && block.coders.iter().all(|coder| coder.encoder_method_id() != AES);
        // Several threads are opened without the limit on memory, so what every block needs has to be known.
        if !shared {
            return 1;
        }
        // A filter such as BCJ behind the LZMA2 decoder is applied on the way out.
        let Ok((found, unit)) = scan(raw, offset, size) else {
            return 1;
        };
        largest = largest.max(unit);
        if size > 1 << 20 {
            units = units.max(found);
        }
        offset += size;
    }
    if units < 2 {
        return 1;
    }
    let affordable = memory / largest.max(1);
    // One thread needs no units at all, so it is always within reach.
    affordable.min(wanted.min(units).into()).max(1) as u32
}

/// The number of independent units of an LZMA2 stream and the memory the largest takes.
fn scan(raw: &mut Source, start: u64, size: u64) -> io::Result<(u32, u64)> {
    let mut at = start;
    let end = start + size;
    let (mut units, mut packed, mut unpacked, mut largest) = (0u32, 0u64, 0u64, 0u64);
    while at < end {
        let mut head = [0u8; 6];
        raw.seek(SeekFrom::Start(at))?;
        let wanted = head.len().min((end - at) as usize);
        raw.read_exact(&mut head[..wanted])?;
        let control = head[0];
        if control == 0 {
            break;
        }
        if control >= 0xE0 || control == 1 {
            units += 1;
            packed = 0;
            unpacked = 0;
        }
        let (header, data, output) = if control >= 0x80 {
            let output = (u64::from(control & 0x1F) << 16 | u64::from(head[1]) << 8 | u64::from(head[2])) + 1;
            let data = (u64::from(head[3]) << 8 | u64::from(head[4])) + 1;
            (if control >= 0xC0 { 6 } else { 5 }, data, output)
        } else if control <= 2 {
            let data = (u64::from(head[1]) << 8 | u64::from(head[2])) + 1;
            (3, data, data)
        } else {
            return Err(io::ErrorKind::InvalidData.into());
        };
        packed += header + data;
        unpacked += output;
        // Its window, the finished output and one more of each waiting in the queue.
        largest = largest.max(packed * 2 + unpacked * 3);
        at += header + data;
    }
    Ok((units, largest))
}

fn unpack(open: impl Fn() -> io::Result<Source>, password: Option<String>, memory: u64, wanted: u32, listener: &Listener) -> Result<(), Error> {
    let password = password.map_or_else(Password::empty, |p| Password::new(&p));
    let limit = usize::try_from(memory / 1024).unwrap_or(usize::MAX);
    let mut reader = ArchiveReader::new_with_memory_limit(open()?, password.clone(), limit)?;
    let count = threads(&mut reader, memory, wanted, &mut open()?);
    if count > 1 {
        // The limit rules out several threads altogether; `threads` has checked what they need.
        reader = ArchiveReader::new(open()?, password)?;
        reader.set_thread_count(count);
    }
    let names: Vec<(&str, u64)> = reader
        .archive()
        .files
        .iter()
        .filter(|file| file.has_stream && !file.is_directory)
        .map(|file| (file.name.as_str(), file.size))
        .collect();
    if !listener.list(&names) {
        return Err(cancelled());
    }
    drop(names);
    let mut buffer = vec![0u8; BUFFER];
    let mut open_entry = false;
    reader.for_each_entries(|entry, data| {
        // The reader has compared the checksum of the entry before.
        if std::mem::take(&mut open_entry) {
            listener.advance(0)?;
        }
        if entry.is_directory || !entry.has_stream {
            return Ok(true);
        }
        let Some(path) = listener.entry(&entry.name, entry.size)? else {
            return Ok(true);
        };
        let mut file = File::create(path)?;
        loop {
            let count = data.read(&mut buffer)?;
            if count == 0 {
                break;
            }
            file.write_all(&buffer[..count])?;
            listener.advance(count as u64)?;
        }
        open_entry = true;
        Ok(true)
    })?;
    if open_entry {
        listener.advance(0)?;
    }
    Ok(())
}

/// Writes the files of a 7z archive to where the listener wants them. Returns null, or why not.
///
/// # Safety
/// Called by NativeArchives with arrays of the same number of parts.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeArchives_sevenZip(
    env: *mut JNIEnv,
    _: jobject,
    names: jobjectArray,
    spans: jlongArray,
    key: jbyteArray,
    password: jstring,
    memory: jlong,
    threads: jint,
    listener: jobject,
) -> jstring {
    let Some(listener) = Listener::new(env, listener) else {
        return null_mut();
    };
    let open = || source(env, names, spans, key);
    let password = text(env, password);
    let result = catch_unwind(AssertUnwindSafe(|| {
        unpack(open, password, memory.max(1 << 20) as u64, threads.max(1) as u32, &listener)
    }));
    // An exception thrown by the listener is already on its way.
    if listener.failed() {
        return null_mut();
    }
    match result {
        Ok(Ok(())) => null_mut(),
        Ok(Err(error)) => string(env, &describe(&error)),
        Err(_) => string(env, "error: damaged archive"),
    }
}

// ---- streams ----------------------------------------------------------------------------------

/// Frames of a zstd file one after another.
struct Zstd<R: Read> {
    decoder: Option<ruzstd::decoding::StreamingDecoder<R, ruzstd::decoding::FrameDecoder>>,
}

impl<R: Read> Zstd<R> {
    fn new(input: R) -> io::Result<Self> {
        let decoder = ruzstd::decoding::StreamingDecoder::new(input).map_err(io::Error::other)?;
        Ok(Self {
            decoder: Some(decoder),
        })
    }
}

impl<R: Read + Seek> Read for Zstd<R> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        while let Some(decoder) = &mut self.decoder {
            let count = decoder.read(buffer)?;
            if count > 0 || buffer.is_empty() {
                return Ok(count);
            }
            let mut input = self.decoder.take().unwrap().into_inner();
            let mut head = [0u8; 4];
            loop {
                let mut filled = 0;
                while filled < head.len() {
                    let count = input.read(&mut head[filled..])?;
                    if count == 0 {
                        return Ok(0);
                    }
                    filled += count;
                }
                let magic = u32::from_le_bytes(head);
                if (0x184D_2A50..=0x184D_2A5F).contains(&magic) {
                    // A skippable frame: its size, then that many bytes.
                    input.read_exact(&mut head)?;
                    input.seek(SeekFrom::Current(u32::from_le_bytes(head).into()))?;
                } else if magic == 0xFD2F_B528 {
                    input.seek(SeekFrom::Current(-4))?;
                    break;
                } else {
                    return Err(io::ErrorKind::InvalidData.into());
                }
            }
            *self = Self::new(input)?;
        }
        Ok(0)
    }
}

const STREAM_XZ: jint = 1;
const STREAM_ZSTD: jint = 2;

type Stream = Box<dyn Read>;

/// A handle for `readStream`, or 0.
///
/// # Safety
/// Called by NativeArchives.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeArchives_openStream(
    env: *mut JNIEnv,
    _: jobject,
    kind: jint,
    names: jobjectArray,
    spans: jlongArray,
    key: jbyteArray,
    memory: jlong,
) -> jlong {
    let result = catch_unwind(AssertUnwindSafe(|| -> io::Result<Stream> {
        let input = source(env, names, spans, key)?;
        let limit = u32::try_from(memory / 1024).unwrap_or(u32::MAX);
        Ok(match kind {
            STREAM_XZ => Box::new(XzReader::new_mem_limit(input, true, limit)),
            STREAM_ZSTD => Box::new(Zstd::new(input)?),
            _ => return Err(io::ErrorKind::Unsupported.into()),
        })
    }));
    match result {
        Ok(Ok(stream)) => Box::into_raw(Box::new(stream)) as jlong,
        _ => 0,
    }
}

/// A raw LZMA stream of known length held in memory, as UnityFS stores its blocks.
///
/// # Safety
/// Called by NativeArchives with a range inside `data`.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeArchives_openLzma(
    env: *mut JNIEnv,
    _: jobject,
    data: jbyteArray,
    offset: jint,
    length: jint,
    size: jlong,
) -> jlong {
    let j = &**env;
    if data.is_null() || offset < 0 || length < 5 || length > j.GetArrayLength.unwrap()(env, data) - offset {
        return 0;
    }
    let mut packed = vec![0u8; length as usize];
    j.GetByteArrayRegion.unwrap()(env, data, offset, length, packed.as_mut_ptr().cast());
    let result = catch_unwind(|| raw_lzma(packed, size as u64));
    match result {
        Ok(Ok(stream)) => Box::into_raw(Box::new(stream)) as jlong,
        _ => 0,
    }
}

fn raw_lzma(packed: Vec<u8>, size: u64) -> io::Result<Stream> {
    let props = packed[0];
    let dictionary = u32::from_le_bytes([packed[1], packed[2], packed[3], packed[4]]);
    // A match cannot reach further back than this block's entire output.
    let dictionary = u32::try_from(size).map_or(dictionary, |size| dictionary.min(size));
    let mut input = Cursor::new(packed);
    input.set_position(5);
    let mut reader = LzmaReader::new_with_props(input, size, props, dictionary, None)
        .map_err(io::Error::other)?;
    // Accepts the end marker some packers add although the block table gives the length.
    reader.set_relaxed_end_condition(false);
    Ok(Box::new(reader))
}

/// Bytes read, 0 at the end, -1 when the data is damaged.
///
/// # Safety
/// `handle` comes from this module and is used by one thread at a time.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeArchives_readStream(
    env: *mut JNIEnv,
    _: jobject,
    handle: jlong,
    output: jbyteArray,
    offset: jint,
    length: jint,
) -> jint {
    let j = &**env;
    if handle == 0 || output.is_null() || offset < 0 || length < 0 || length > j.GetArrayLength.unwrap()(env, output) - offset {
        return -1;
    }
    let stream = &mut *(handle as *mut Stream);
    let mut buffer = vec![0u8; (length as usize).min(BUFFER)];
    match catch_unwind(AssertUnwindSafe(|| stream.read(&mut buffer))) {
        Ok(Ok(count)) => {
            j.SetByteArrayRegion.unwrap()(env, output, offset, count as jint, buffer.as_ptr().cast());
            count as jint
        }
        _ => -1,
    }
}

/// # Safety
/// `handle` comes from this module and is not used afterwards.
#[no_mangle]
pub unsafe extern "system" fn Java_org_qaqrevival_amr_unity_NativeArchives_closeStream(
    _: *mut JNIEnv,
    _: jobject,
    handle: jlong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut Stream));
    }
}

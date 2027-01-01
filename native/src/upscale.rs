//! The picture enlarger, a library of its own that is only opened where it is used. The structures
//! follow ark_upscale.h of Arknights-Mod-Tools.
use crate::pixels::Image;
use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::ptr::{null, null_mut};
use std::sync::atomic::{AtomicI32, Ordering};

#[repr(C)]
struct Config {
    models: *const c_char,
    cache: *const c_char,
    device: i32,
    threads: i32,
    memory_mb: i32,
    reserved: i32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Rect {
    x: i32,
    y: i32,
    width: i32,
    height: i32,
}

#[repr(C)]
struct Job {
    input: *const u8,
    output: *mut u8,
    width: i32,
    height: i32,
    input_stride: i32,
    output_stride: i32,
    scale: i32,
    mode: i32,
    alpha: i32,
    region_count: i32,
    regions: *const Rect,
    progress: extern "C" fn(*mut c_void, i32, i32) -> c_int,
    user: *mut c_void,
}

#[repr(C)]
struct Info {
    device: [c_char; 256],
    vulkan: i32,
    fp16: i32,
    tile: [i32; 2],
    budget_mb: i32,
    threads: i32,
}

pub struct Upscaler {
    handle: *mut c_void,
    destroy: extern "C" fn(*mut c_void),
    run: extern "C" fn(*mut c_void, *const Job) -> c_int,
    describe: extern "C" fn(*mut c_void, *mut Info) -> c_int,
    error: extern "C" fn() -> *const c_char,
}

/// Four numbers shared with the Java side, which looks at them while a page is computed.
pub const CONTROL_DONE: usize = 0;
pub const CONTROL_TOTAL: usize = 1;
pub const CONTROL_STOP: usize = 2;
pub const CONTROL_WAIT: usize = 3;

extern "C" fn progress(user: *mut c_void, done: i32, total: i32) -> c_int {
    let control = unsafe { &*(user as *const [AtomicI32; 4]) };
    control[CONTROL_TOTAL].store(total, Ordering::Relaxed);
    control[CONTROL_DONE].store(done, Ordering::Relaxed);
    // A hot phone gets a pause between two tiles.
    while control[CONTROL_WAIT].load(Ordering::Relaxed) != 0 && control[CONTROL_STOP].load(Ordering::Relaxed) == 0 {
        std::thread::sleep(std::time::Duration::from_millis(50));
    }
    control[CONTROL_STOP].load(Ordering::Relaxed)
}

#[cfg(windows)]
mod library {
    use std::ffi::{c_char, c_void};
    #[link(name = "kernel32")]
    extern "system" {
        fn LoadLibraryA(name: *const c_char) -> *mut c_void;
        fn GetProcAddress(module: *mut c_void, name: *const c_char) -> *mut c_void;
    }
    pub unsafe fn open(name: *const c_char) -> *mut c_void {
        LoadLibraryA(name)
    }
    pub unsafe fn symbol(module: *mut c_void, name: *const c_char) -> *mut c_void {
        GetProcAddress(module, name)
    }
}

#[cfg(unix)]
mod library {
    use std::ffi::{c_char, c_int, c_void};
    extern "C" {
        fn dlopen(name: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(module: *mut c_void, name: *const c_char) -> *mut c_void;
    }
    pub unsafe fn open(name: *const c_char) -> *mut c_void {
        dlopen(name, 2)
    }
    pub unsafe fn symbol(module: *mut c_void, name: *const c_char) -> *mut c_void {
        dlsym(module, name)
    }
}

impl Upscaler {
    pub fn open(path: &str, models: &str, cache: Option<&str>, device: i32, memory_mb: i32) -> Result<Upscaler, String> {
        let text = |s: &str| CString::new(s).map_err(|_| "Bad path".to_string());
        let (path, models) = (text(path)?, text(models)?);
        let cache = cache.map(text).transpose()?;
        unsafe {
            // Stays loaded with the process: drivers do not survive being unloaded.
            let module = library::open(path.as_ptr());
            if module.is_null() {
                return Err(format!("Cannot open {}", path.to_string_lossy()));
            }
            macro_rules! function {
                ($name:literal) => {{
                    let found = library::symbol(module, $name.as_ptr());
                    if found.is_null() {
                        return Err(format!("{} is missing", $name.to_string_lossy()));
                    }
                    std::mem::transmute(found)
                }};
            }
            let create: extern "C" fn(*const Config) -> *mut c_void = function!(c"ark_create");
            let error: extern "C" fn() -> *const c_char = function!(c"ark_error");
            let mut made = Upscaler {
                handle: null_mut(),
                destroy: function!(c"ark_destroy"),
                run: function!(c"ark_upscale"),
                describe: function!(c"ark_describe"),
                error,
            };
            let cache = cache.as_ref().map_or(null(), |it| it.as_ptr());
            made.handle = create(&Config { models: models.as_ptr(), cache, device, threads: 0, memory_mb, reserved: 0 });
            if made.handle.is_null() {
                return Err(made.reason());
            }
            Ok(made)
        }
    }

    fn reason(&self) -> String {
        let text = (self.error)();
        if text.is_null() { "Unknown failure".into() } else { unsafe { CStr::from_ptr(text) }.to_string_lossy().into_owned() }
    }

    /// Ok(false) when it was stopped. The pictures are 0xAARRGGBB words, the library takes R first.
    pub fn enlarge(
        &self, source: &mut Image, target: &mut Image, mode: i32, premultiplied: bool, regions: &[Rect], control: &[AtomicI32; 4],
    ) -> Result<bool, String> {
        if source.w == 0 || target.w % source.w != 0 || target.w / source.w * source.h != target.h {
            return Err("Bad picture size".into());
        }
        let swap = |image: &mut Image| {
            for p in &mut image.px {
                *p = *p & 0xff00_ff00 | (*p & 0xff) << 16 | *p >> 16 & 0xff;
            }
        };
        swap(source);
        let result = (self.run)(self.handle, &Job {
            input: source.px.as_ptr().cast(),
            output: target.px.as_mut_ptr().cast(),
            width: source.w as i32,
            height: source.h as i32,
            input_stride: 0,
            output_stride: 0,
            scale: (target.w / source.w) as i32,
            mode,
            alpha: premultiplied as i32,
            region_count: regions.len() as i32,
            regions: if regions.is_empty() { null() } else { regions.as_ptr() },
            progress,
            user: control.as_ptr() as *mut c_void,
        });
        swap(source);
        match result {
            0 => {
                swap(target);
                Ok(true)
            }
            1 => Ok(false),
            _ => Err(self.reason()),
        }
    }

    pub fn describe(&self) -> String {
        let mut info = Info { device: [0; 256], vulkan: 0, fp16: 0, tile: [0; 2], budget_mb: 0, threads: 0 };
        if (self.describe)(self.handle, &mut info) != 0 {
            return self.reason();
        }
        let device = unsafe { CStr::from_ptr(info.device.as_ptr()) }.to_string_lossy();
        format!("{device} · vulkan={} · fp16={} · tile={}/{} · {} MB · {} threads",
            info.vulkan, info.fp16, info.tile[0], info.tile[1], info.budget_mb, info.threads)
    }
}

impl Drop for Upscaler {
    fn drop(&mut self) {
        if !self.handle.is_null() {
            (self.destroy)(self.handle);
        }
    }
}

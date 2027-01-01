//! Borrowed Java arrays. ART keeps large arrays in place and hands out their
//! address, so nothing here copies a page or stops the collector.
use jni_sys::{jarray, jbyte, jbyteArray, jint, jintArray, jobjectArray, JNIEnv, JNI_ABORT};
use std::ops::{Deref, DerefMut};
use std::ptr::null_mut;
use std::slice;

pub type Env = *mut JNIEnv;

macro_rules! call {
    ($env:expr, $name:ident $(, $arg:expr)*) => { ((**$env).$name.unwrap())($env $(, $arg)*) };
}
pub(crate) use call;

pub struct Array<T> {
    env: Env,
    array: jarray,
    data: *mut T,
    size: usize,
    write: bool,
}

pub type Bytes = Array<u8>;
pub type Words = Array<u32>;

impl Array<u8> {
    pub unsafe fn bytes(env: Env, array: jbyteArray, write: bool) -> Option<Self> {
        if array.is_null() {
            return None;
        }
        let size = call!(env, GetArrayLength, array) as usize;
        let data = call!(env, GetByteArrayElements, array, null_mut());
        (!data.is_null()).then_some(Array { env, array, data: data.cast(), size, write })
    }
}

impl Array<u32> {
    pub unsafe fn words(env: Env, array: jintArray, write: bool) -> Option<Self> {
        if array.is_null() {
            return None;
        }
        let size = call!(env, GetArrayLength, array) as usize;
        let data = call!(env, GetIntArrayElements, array, null_mut());
        (!data.is_null()).then_some(Array { env, array, data: data.cast(), size, write })
    }
}

impl<T> Deref for Array<T> {
    type Target = [T];
    fn deref(&self) -> &[T] {
        unsafe { slice::from_raw_parts(self.data, self.size) }
    }
}

impl<T> DerefMut for Array<T> {
    fn deref_mut(&mut self) -> &mut [T] {
        unsafe { slice::from_raw_parts_mut(self.data, self.size) }
    }
}

impl<T> Drop for Array<T> {
    fn drop(&mut self) {
        let mode = if self.write { 0 } else { JNI_ABORT };
        unsafe {
            if size_of::<T>() == 1 {
                call!(self.env, ReleaseByteArrayElements, self.array, self.data.cast::<jbyte>(), mode)
            } else {
                call!(self.env, ReleaseIntArrayElements, self.array, self.data.cast::<jint>(), mode)
            }
        }
    }
}

/// Just one span of an array. A texture is a small part of the file it is stored in, and a VM that
/// cannot lend an array would copy all of that file for each of them.
pub unsafe fn span(env: Env, array: jbyteArray, offset: usize, size: usize) -> Option<Vec<u8>> {
    if array.is_null() || offset.checked_add(size)? > call!(env, GetArrayLength, array) as usize {
        return None;
    }
    let mut data = Vec::<u8>::with_capacity(size);
    call!(env, GetByteArrayRegion, array, offset as jint, size as jint, data.as_mut_ptr().cast());
    data.set_len(size);
    Some(data)
}

pub unsafe fn new_bytes(env: Env, data: &[u8]) -> jbyteArray {
    let array = call!(env, NewByteArray, data.len() as jint);
    if !array.is_null() {
        call!(env, SetByteArrayRegion, array, 0, data.len() as jint, data.as_ptr().cast());
    }
    array
}

pub unsafe fn new_array(env: Env, parts: &[Option<Vec<u8>>]) -> jobjectArray {
    let class = call!(env, FindClass, c"[B".as_ptr());
    if class.is_null() {
        return null_mut();
    }
    let result = call!(env, NewObjectArray, parts.len() as jint, class, null_mut());
    if result.is_null() {
        return null_mut();
    }
    for (i, part) in parts.iter().enumerate() {
        if let Some(data) = part {
            let bytes = new_bytes(env, data);
            if bytes.is_null() {
                return null_mut();
            }
            call!(env, SetObjectArrayElement, result, i as jint, bytes);
            call!(env, DeleteLocalRef, bytes);
        }
    }
    result
}

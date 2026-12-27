use std::fmt::Arguments;

use libc::c_int;

#[cfg(target_os = "android")]
use std::ffi::{CString, c_char};

#[allow(dead_code)]
pub const ANDROID_LOG_INFO: c_int = 4;
#[allow(dead_code)]
pub const ANDROID_LOG_WARN: c_int = 5;
#[allow(dead_code)]
pub const ANDROID_LOG_ERROR: c_int = 6;

#[cfg(target_os = "android")]
#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(priority: c_int, tag: *const c_char, message: *const c_char) -> c_int;
}

#[cfg(target_os = "android")]
pub fn write(priority: c_int, args: Arguments<'_>) {
    let Ok(message) = CString::new(args.to_string()) else {
        return;
    };
    unsafe {
        __android_log_write(priority, c"SelfHook".as_ptr(), message.as_ptr());
    }
}

#[cfg(not(target_os = "android"))]
pub fn write(_priority: c_int, args: Arguments<'_>) {
    eprintln!("[SelfHook] {args}");
}

#[macro_export]
macro_rules! logi {
    ($($arguments:tt)*) => {
        $crate::logging::write(
            $crate::logging::ANDROID_LOG_INFO,
            ::core::format_args!($($arguments)*),
        )
    };
}

#[macro_export]
macro_rules! logw {
    ($($arguments:tt)*) => {
        $crate::logging::write(
            $crate::logging::ANDROID_LOG_WARN,
            ::core::format_args!($($arguments)*),
        )
    };
}

#[macro_export]
macro_rules! loge {
    ($($arguments:tt)*) => {
        $crate::logging::write(
            $crate::logging::ANDROID_LOG_ERROR,
            ::core::format_args!($($arguments)*),
        )
    };
}

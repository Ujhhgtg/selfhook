mod aarch64;
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
mod elf;
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
mod inline_hook;
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
mod logging;
mod memory;

#[cfg(target_os = "android")]
mod android_entry {
    use crate::{elf::ArtSymbolResolver, inline_hook, loge, logi};
    use jni_sys::{JNI_ERR, JNI_OK, JNI_VERSION_1_6, JNIEnv, JavaVM, jint};
    use std::ffi::{c_char, c_void};
    use std::sync::OnceLock;

    type SymbolResolverFn = unsafe extern "C" fn(*const c_char, usize, bool) -> *mut c_void;
    type InlineHookFn = unsafe extern "C" fn(*mut c_void, *mut c_void) -> *mut c_void;
    type InlineUnhookFn = unsafe extern "C" fn(*mut c_void) -> bool;

    unsafe extern "C" {
        fn selfhook_bridge_init(
            env: *mut JNIEnv,
            resolver: Option<SymbolResolverFn>,
            hook: Option<InlineHookFn>,
            unhook: Option<InlineUnhookFn>,
        ) -> bool;
    }

    static ART_SYMBOLS: OnceLock<ArtSymbolResolver> = OnceLock::new();

    unsafe extern "C" fn resolve_symbol(
        name: *const c_char,
        length: usize,
        prefix: bool,
    ) -> *mut c_void {
        if name.is_null() || length == 0 {
            return std::ptr::null_mut();
        }
        let bytes = unsafe { std::slice::from_raw_parts(name.cast::<u8>(), length) };
        let Ok(name) = std::str::from_utf8(bytes) else {
            return std::ptr::null_mut();
        };
        ART_SYMBOLS.get().map_or(std::ptr::null_mut(), |symbols| {
            symbols.resolve(name, prefix) as *mut c_void
        })
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn JNI_OnLoad(vm: *mut JavaVM, _reserved: *mut c_void) -> jint {
        if vm.is_null() {
            return JNI_ERR;
        }
        let mut env_ptr: *mut c_void = std::ptr::null_mut();
        let rc = unsafe { ((**vm).v1_2.GetEnv)(vm, &mut env_ptr, JNI_VERSION_1_6) };
        if rc != JNI_OK || env_ptr.is_null() {
            return JNI_ERR;
        }
        let env = env_ptr.cast::<JNIEnv>();

        let resolver_fn: Option<SymbolResolverFn> = match ArtSymbolResolver::load() {
            Some(symbols) => {
                let _ = ART_SYMBOLS.set(symbols);
                Some(resolve_symbol)
            }
            None => {
                loge!("failed to load ART ELF symbol table");
                None
            }
        };

        let ok = unsafe {
            selfhook_bridge_init(
                env,
                resolver_fn,
                Some(inline_hook::hook),
                Some(inline_hook::unhook),
            )
        };
        if ok {
            logi!("LSPlant initialized");
        } else {
            loge!("LSPlant initialization failed");
        }
        JNI_VERSION_1_6
    }
}

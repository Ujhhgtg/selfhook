use std::env;
use std::path::PathBuf;

fn main() {
    println!("cargo:rerun-if-env-changed=SELFHOOK_ANDROID_NDK");
    println!("cargo:rerun-if-env-changed=SELFHOOK_ANDROID_API");
    println!("cargo:rerun-if-env-changed=CMAKE");
    println!("cargo:rerun-if-env-changed=CMAKE_MAKE_PROGRAM");

    let android = env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android");
    let manifest = PathBuf::from(env::var_os("CARGO_MANIFEST_DIR").unwrap());
    let root = manifest.parent().unwrap();
    for source in [
        manifest.join("CMakeLists.txt"),
        manifest.join("cpp"),
        root.join("third_party/xz-embedded/linux"),
        root.join("third_party/xz-embedded/userspace"),
    ] {
        println!("cargo:rerun-if-changed={}", source.display());
    }

    let mut config = cmake::Config::new(&manifest);
    config.generator("Ninja").profile("RelWithDebInfo");
    if let Some(ninja) = env::var_os("CMAKE_MAKE_PROGRAM") {
        config.define("CMAKE_MAKE_PROGRAM", ninja);
    }

    if android {
        assert_eq!(
            env::var("TARGET").unwrap(),
            "aarch64-linux-android",
            "SelfHook currently supports arm64-v8a (aarch64-linux-android) only"
        );
        let ndk = PathBuf::from(
            env::var_os("SELFHOOK_ANDROID_NDK")
                .expect("SELFHOOK_ANDROID_NDK must be set when building for Android"),
        );
        let api = env::var("SELFHOOK_ANDROID_API").unwrap_or_else(|_| "26".to_owned());
        config
            .define(
                "CMAKE_TOOLCHAIN_FILE",
                ndk.join("build/cmake/android.toolchain.cmake"),
            )
            .define("ANDROID_ABI", "arm64-v8a")
            .define("ANDROID_PLATFORM", format!("android-{api}"))
            .define("ANDROID_STL", "c++_static")
            .define("ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES", "ON");

        let lsplant = root.join("third_party/lsplant");
        println!(
            "cargo:rerun-if-changed={}",
            lsplant.join("lsplant/src/main/jni").display()
        );
    }

    let install = config.build();
    println!(
        "cargo:rustc-link-search=native={}",
        install.join("lib").display()
    );
    println!("cargo:rustc-link-lib=static=selfhook_xz");

    if !android {
        return;
    }

    for library in [
        "selfhook_bridge",
        "lsplant_static",
        "dex_builder_static",
        "selfhook_compiler_rt",
        "c++_static",
        "c++abi",
    ] {
        println!("cargo:rustc-link-lib=static={library}");
    }
    for library in ["log", "z", "dl", "m"] {
        println!("cargo:rustc-link-lib={library}");
    }
    println!("cargo:rustc-link-arg=-Wl,--exclude-libs,ALL");
    println!("cargo:rustc-link-arg=-Wl,--no-undefined");
    println!("cargo:rustc-link-arg=-Wl,-z,max-page-size=16384");
}

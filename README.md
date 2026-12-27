# SelfHook

An in-process Android ART hooking library with a [libxposed API 102](https://github.com/libxposed/api)-compatible Kotlin API.

Designed for Android apps that need to hook themselves to work around broken OEM ROM modifications.

## Features

- **Simple libxposed API 102 ergonomics**: call `SelfHook.init()` once, then use `SelfHook` like a standard `XposedModule` (`hook`, `hookClassInitializer`, `deoptimize`, `getInvoker`, `HookBuilder`, `HookHandle`, `ExceptionMode`, atomic `setId` / `replaceHook`).
- **Self-contained native engine**: embeds [JingMatrix/LSPlant](https://github.com/JingMatrix/LSPlant), a self-written Rust AArch64 inline hook engine (with BTI/PAC/dual-mapped `memfd` support), and a Rust ELF + `.gnu_debugdata` (XZ) ART symbol resolver — no Dobby and no `libc++_shared.so`.
- **Android 15+ ready**: 16 KB page-aligned `libselfhook.so`, `arm64-v8a` (`minSdk 26`).

## Usage

```kotlin
import dev.ujhhgtg.selfhook.SelfHook
import dev.ujhhgtg.selfhook.SelfHook.ExceptionMode
import dev.ujhhgtg.selfhook.SelfHook.Invoker

// 1. Initialize once (idempotent & thread-safe)
if (SelfHook.init()) {
    // 2. Hook methods or constructors using standard libxposed API 102 style
    val handle = SelfHook.hook(targetMethod)
        .setPriority(SelfHook.PRIORITY_HIGHEST)
        .setExceptionMode(ExceptionMode.PROTECTIVE)
        .setId("fix-rom-bug")
        .intercept { chain ->
            val result = chain.proceed()
            // Adjust result or arguments as needed
            result
        }

    // Invoke original or partial hook chain
    val original = SelfHook.getInvoker(targetMethod)
        .setType(Invoker.Type.ORIGIN)
        .invoke(receiver, arg1)

    // Atomically replace or unhook
    val updated = handle.replaceHook { chain -> chain.proceed() }
    updated.unhook()
}
```

> **Note on Hidden APIs**: `SelfHook` intentionally does not bundle a Hidden API bypass. If you need to reflect on `@hide` Android framework or OEM ROM members on Android 9+, pair `SelfHook` with a dedicated hidden API exemption library before reflecting target `Method`/`Constructor` objects.

## Building

Submodules (`third_party/lsplant` + `dex_builder` and `third_party/xz-embedded`) must be initialized:

```bash
git submodule update --init --recursive
```

Then build the Android library (Gradle automatically compiles `native/` via Cargo + NDK):

```bash
./gradlew :selfhook:assembleRelease
./gradlew :selfhook:testDebugUnitTest
```

Run Rust host unit tests:

```bash
cargo test --manifest-path native/Cargo.toml
```

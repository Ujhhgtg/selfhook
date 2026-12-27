import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/**
 * Builds the `native/` cdylib with Cargo for one or more Android Rust targets and lays the results
 * out as `<outputDir>/<abi>/lib<name>.so`.
 *
 * The Android NDK toolchain is passed to Cargo and CMake exclusively through environment variables
 * (`CARGO_TARGET_<TRIPLE>_LINKER`, `CC_<triple>`, `CXX_<triple>`, `AR_<triple>`,
 * `SELFHOOK_ANDROID_NDK`, `SELFHOOK_ANDROID_API`, and optionally `CMAKE` / `CMAKE_MAKE_PROGRAM`).
 */
abstract class CargoBuildTask
@Inject
constructor(
    private val exec: ExecOperations,
    private val files: FileSystemOperations,
) : DefaultTask() {
    /** Crate sources, native C/C++ bridge, CMake config, manifest, lockfile and toolchain file. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val crateSources: ConfigurableFileCollection

    @get:Internal abstract val crateDirectory: DirectoryProperty

    /** Shared Cargo target directory; Cargo's own lock serializes concurrent builds. */
    @get:Internal abstract val cargoTargetDirectory: DirectoryProperty

    /** Output Android ABI directory name to Rust target triple. */
    @get:Input abstract val targets: MapProperty<String, String>

    @get:Input abstract val libraryName: Property<String>

    /** Cargo executable; defaults to `cargo` on PATH. */
    @get:Input abstract val cargo: Property<String>

    /** Optional rustup toolchain override (`RUSTUP_TOOLCHAIN`); otherwise rust-toolchain.toml. */
    @get:Input @get:Optional abstract val rustToolchain: Property<String>

    /** Android NDK root directory. */
    @get:Input abstract val ndkDirectory: Property<String>

    /** Optional Android SDK directory for locating SDK-bundled CMake/Ninja when installed. */
    @get:Input @get:Optional abstract val sdkDirectory: Property<String>

    /** Preferred Android SDK CMake version (falls back to `cmake` on PATH). */
    @get:Input @get:Optional abstract val cmakeVersion: Property<String>

    @get:Input abstract val androidApiLevel: Property<Int>

    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun build() {
        val crate = crateDirectory.get().asFile
        val targetDir = cargoTargetDirectory.get().asFile
        val output = outputDirectory.get().asFile
        files.delete { delete(output) }
        for ((abi, triple) in targets.get()) {
            val toolchainEnvironment = linkerEnvironment(triple)
            val lockfileExists = crate.resolve("Cargo.lock").isFile
            exec.exec {
                workingDir = crate
                executable = cargo.get()
                args("build", "--release")
                if (lockfileExists) {
                    args("--locked")
                }
                args(
                    "--manifest-path",
                    crate.resolve("Cargo.toml").path,
                    "--target",
                    triple,
                )
                environment("CARGO_TARGET_DIR", targetDir.path)
                rustToolchain.orNull?.let { environment("RUSTUP_TOOLCHAIN", it) }
                toolchainEnvironment.forEach { (key, value) -> environment(key, value) }
            }
            val fileName = "lib${libraryName.get()}.so"
            val artifact = targetDir.resolve("$triple/release/$fileName")
            if (!artifact.isFile) {
                throw GradleException("cargo did not produce $artifact")
            }
            artifact.copyTo(output.resolve("$abi/$fileName"), overwrite = true)
        }
    }

    private fun linkerEnvironment(triple: String): Map<String, String> {
        val ndk = File(ndkDirectory.get())
        val bin = ndk.resolve("toolchains/llvm/prebuilt/${ndkHostTag()}/bin")
        val suffix = if (isWindows()) ".cmd" else ""
        val exe = if (isWindows()) ".exe" else ""
        val api = androidApiLevel.get()
        val clang = bin.resolve("${clangPrefix(triple)}$api-clang$suffix")
        val clangxx = bin.resolve("${clangPrefix(triple)}$api-clang++$suffix")
        val ar = bin.resolve("llvm-ar$exe")
        if (!clang.isFile) throw GradleException("NDK clang not found: $clang")
        val cargoKey = triple.uppercase().replace('-', '_')
        val ccKey = triple.replace('-', '_')
        val env =
            mutableMapOf(
                "CARGO_TARGET_${cargoKey}_LINKER" to clang.path,
                "CARGO_TARGET_${cargoKey}_AR" to ar.path,
                "CC_$ccKey" to clang.path,
                "CXX_$ccKey" to clangxx.path,
                "AR_$ccKey" to ar.path,
                "SELFHOOK_ANDROID_NDK" to ndk.path,
                "SELFHOOK_ANDROID_API" to api.toString(),
            )
        val sdk = sdkDirectory.orNull?.let(::File)
        val cmakeVer = cmakeVersion.orNull
        if (sdk != null && cmakeVer != null) {
            val cmakeBin = sdk.resolve("cmake/$cmakeVer/bin")
            val cmakeExe = cmakeBin.resolve("cmake$exe")
            val ninjaExe = cmakeBin.resolve("ninja$exe")
            if (cmakeExe.isFile) env["CMAKE"] = cmakeExe.path
            if (ninjaExe.isFile) env["CMAKE_MAKE_PROGRAM"] = ninjaExe.path
        }
        return env.filterKeys { System.getenv(it) == null }
    }

    private fun clangPrefix(triple: String): String =
        when (triple) {
            "armv7-linux-androideabi" -> "armv7a-linux-androideabi"
            else -> triple
        }

    private fun isWindows() = System.getProperty("os.name").orEmpty().startsWith("Windows")

    private fun ndkHostTag(): String {
        val os = System.getProperty("os.name").orEmpty()
        return when {
            os.startsWith("Linux") -> "linux-x86_64"
            os.startsWith("Mac") -> "darwin-x86_64"
            os.startsWith("Windows") -> "windows-x86_64"
            else -> throw GradleException("unsupported NDK host: $os")
        }
    }
}

/** Shared wiring for tasks that build the repository's `native/` crate. */
fun CargoBuildTask.configureNativeCrate(rootDirectory: File) {
    val crate = rootDirectory.resolve("native")
    val thirdParty = rootDirectory.resolve("third_party")
    crateDirectory.set(crate)
    crateSources.from(
        crate.resolve("src"),
        crate.resolve("cpp"),
        crate.resolve("build.rs"),
        crate.resolve("CMakeLists.txt"),
        crate.resolve("Cargo.toml"),
        crate.resolve("Cargo.lock"),
        crate.resolve("rust-toolchain.toml"),
        thirdParty.resolve("lsplant/lsplant/src/main/jni"),
        thirdParty.resolve("xz-embedded/linux"),
        thirdParty.resolve("xz-embedded/userspace"),
    )
    cargoTargetDirectory.set(crate.resolve("target"))
    libraryName.set("selfhook")
    cargo.convention(
        project.providers
            .gradleProperty("selfhook.cargo")
            .orElse(project.providers.environmentVariable("CARGO"))
            .orElse("cargo"),
    )
    rustToolchain.set(project.providers.gradleProperty("selfhook.rustToolchain"))
    androidApiLevel.convention(26)
}

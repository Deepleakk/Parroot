package my.parroot.tool.proot

import android.content.Context
import java.io.File
import my.parroot.tool.abi.AbiCatalog

/**
 * Locates the PRoot toolchain for this device.
 *
 * Android 10+ (SELinux W^X) forbids execve() of files in an app's private
 * data directory: unpacking proot from assets into filesDir leaves a 0755
 * binary that still fails with EACCES ("Permission denied"). Native
 * libraries are extracted by the package manager into nativeLibraryDir
 * (/data/app/<pkg>/lib/<abi>/), which the app IS allowed to execute.
 *
 * CI therefore packages the prebuilt tree as JNI libraries:
 *
 *     jniLibs/<abi>/libproot.so          <- root/bin/proot
 *     jniLibs/<abi>/libprootloader.so    <- root/libexec/proot/loader
 *     jniLibs/<abi>/libprootloader32.so  <- root/libexec/proot/loader32
 *
 * The guest rootfs stays in filesDir; guest binaries do not need execve()
 * from the app's domain because proot loads them through its bundled loader
 * (which is why PROOT_LOADER must point at the nativeLibraryDir copy).
 */
class ProotRuntime(private val context: Context) {

    /** Result of resolving a runnable proot for this device. */
    sealed class State {
        data class Ready(
            val abi: String,
            val binary: File,
            val loader: File,
            val loader32: File?
        ) : State()

        data class Failed(val abi: String, val message: String) : State()
    }

    private val nativeDir: File
        get() = File(context.applicationInfo.nativeLibraryDir)

    /** Same-named library inside nativeLibraryDir (per-ABI APK has one). */
    fun binaryFor(abi: String): File = File(nativeDir, BINARY_NAME)

    fun ensureReady(): State {
        val abi = AbiCatalog.detected()
        if (abi == AbiCatalog.UNKNOWN) {
            return State.Failed(
                abi,
                "Unsupported CPU. Device reports: " +
                    allDeviceAbis() +
                    " | available: ${AbiCatalog.supportedListText()}"
            )
        }

        val dir = nativeDir
        val binary = File(dir, BINARY_NAME)
        val loader = File(dir, LOADER_NAME)
        val loader32 = File(dir, LOADER32_NAME)

        if (!binary.isFile) {
            return State.Failed(
                abi,
                "PRoot binary missing at ${binary.path} " +
                    "(installed APK has no native lib for $abi)"
            )
        }
        if (!loader.isFile) {
            return State.Failed(
                abi,
                "PRoot loader missing at ${loader.path}"
            )
        }
        return State.Ready(
            abi = abi,
            binary = binary,
            loader = loader,
            loader32 = loader32.takeIf { it.isFile }
        )
    }

    private fun allDeviceAbis(): String =
        android.os.Build.SUPPORTED_ABIS.joinToString(", ")

    companion object {
        const val BINARY_NAME = "libproot.so"
        const val LOADER_NAME = "libprootloader.so"
        const val LOADER32_NAME = "libprootloader32.so"
    }
}

package my.parroot.tool.abi

import android.os.Build

/**
 * Single source of truth for every CPU architecture Parroot understands.
 *
 * Three things are keyed off the same list:
 *  1. which APKs Gradle splits into (`splits.abi` in app/build.gradle),
 *  2. which prebuilt PRoot tree ships as an asset (`assets/proot/<abi>.tar.gz`),
 *  3. which Parrot rootfs gets downloaded at runtime.
 *
 * `universal` is not an ABI: it is the fat APK that carries every entry in
 * [SUPPORTED] at once. At runtime we always resolve down to a real ABI.
 */
object AbiCatalog {

    /** Marker name used in logs/UI for the all-architectures APK. */
    const val UNIVERSAL = "universal"

    /** Returned by [detected] when no shipped ABI matches the device. */
    const val UNKNOWN = "unknown"

    /** ABIs produced by the Gradle splits, in device preference order. */
    val SUPPORTED: List<String> = listOf(
        "arm64-v8a",
        "armeabi-v7a",
        "x86_64",
        "x86"
    )

    /** Legacy/short names that should behave like a supported ABI. */
    private val ALIASES: Map<String, String> = mapOf(
        "armeabi" to "armeabi-v7a"
    )

    /**
     * PRoot tree bundled as an asset per ABI. CI downloads these from
     * github.com/green-green-avk/build-proot-android before every build.
     * Layout inside each tarball: `root/bin/proot` + `root/libexec/proot`.
     *
     * Values are asset *prefixes* without an extension: AGP repackages `.gz`
     * assets, so the real name may be `<abi>.tar` or `<abi>.tar.gz`. The exact
     * file is resolved at runtime with `AssetManager.list()`.
     */
    private val PROOT_ASSETS: Map<String, String> = mapOf(
        "arm64-v8a" to "proot/arm64-v8a",
        "armeabi-v7a" to "proot/armeabi-v7a",
        "x86_64" to "proot/x86_64",
        "x86" to "proot/x86"
    )

    /** Parrot rootfs download per ABI (EXALAB/AnLinux-Resources). */
    private val ROOTFS: Map<String, RootfsSource> = mapOf(
        "arm64-v8a" to RootfsSource(
            dir = "arm64",
            label = "ARM64 (aarch64)",
            fileName = "parrot-rootfs-arm64.tar.xz"
        ),
        "armeabi-v7a" to RootfsSource(
            dir = "armhf",
            label = "ARMv7 hard-float (armhf)",
            fileName = "parrot-rootfs-armhf.tar.xz"
        ),
        "x86_64" to RootfsSource(
            dir = "amd64",
            label = "x86_64 (amd64)",
            fileName = "parrot-rootfs-amd64.tar.xz"
        ),
        "x86" to RootfsSource(
            dir = "i386",
            label = "x86 (i386)",
            fileName = "parrot-rootfs-i386.tar.xz"
        )
    )

    private const val ROOTFS_BASE =
        "https://raw.githubusercontent.com/EXALAB/AnLinux-Resources/master/Rootfs/Parrot"

    data class RootfsSource(
        val dir: String,
        val label: String,
        val fileName: String
    ) {
        val url: String get() = "$ROOTFS_BASE/$dir/$fileName"
    }

    /** Fold aliases (`armeabi` -> `armeabi-v7a`) onto a supported ABI. */
    fun canonical(abi: String): String = ALIASES[abi] ?: abi

    fun isSupported(abi: String): Boolean = canonical(abi) in SUPPORTED

    /**
     * ABI this device should actually use: first entry of
     * [Build.SUPPORTED_ABIS] that we ship binaries for, or `"unknown"`.
     */
    fun detected(): String {
        for (abi in Build.SUPPORTED_ABIS) {
            val candidate = canonical(abi)
            if (candidate in SUPPORTED) return candidate
        }
        return UNKNOWN
    }

    /** Whether the running APK contains native code for [abi] (universal always does). */
    fun apkCovers(abi: String): Boolean {
        val local = Build.SUPPORTED_ABIS.map { canonical(it) }.toSet()
        return canonical(abi) in local
    }

    fun prootAssetPrefix(abi: String): String? = PROOT_ASSETS[canonical(abi)]

    fun rootfs(abi: String): RootfsSource? = ROOTFS[canonical(abi)]

    fun supportedListText(): String = SUPPORTED.joinToString(", ")
}

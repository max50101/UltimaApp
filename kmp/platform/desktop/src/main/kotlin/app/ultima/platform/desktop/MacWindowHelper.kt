package app.ultima.platform.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlinx.coroutines.runInterruptible

/** Build once per source revision on the target Mac. Keep the executable path stable for TCC. */
internal suspend fun macWindowHelper(): Path {
    val source = checkNotNull(DesktopApplications::class.java.getResource("application_window.m")).readBytes()
    val hash = MessageDigest.getInstance("SHA-256").digest(source).joinToString("") { "%02x".format(it) }
    val cache = Path.of(System.getProperty("user.home"), "Library", "Caches", "Ultima", "WindowHelper")
    val privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    Files.createDirectories(cache, privateMode)
    val executable = cache.resolve("UltimaWindow")
    val revision = cache.resolve("revision")
    if (Files.isExecutable(executable) && Files.isRegularFile(revision) && Files.readString(revision) == hash)
        return executable
    val build = Files.createTempDirectory(cache, "build-", privateMode)
    try {
        val file = Files.write(build.resolve("window.m"), source)
        val output = build.resolve("UltimaWindow")
        val compiler = ProcessBuilder(
            "/usr/bin/xcrun", "clang", "-fobjc-arc", "-fblocks", "-mmacosx-version-min=14.0",
            "-framework", "Cocoa", "-framework", "ApplicationServices", "-framework", "ScreenCaptureKit",
            "-framework", "VideoToolbox", "-framework", "CoreMedia", "-framework", "CoreVideo",
            file.toString(), "-o", output.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            check(runInterruptible { compiler.waitFor() } == 0)
        } finally {
            compiler.destroyForcibly()
        }
        Files.move(output, executable, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Files.writeString(revision, hash)
        return executable
    } finally {
        build.toFile().deleteRecursively()
    }
}

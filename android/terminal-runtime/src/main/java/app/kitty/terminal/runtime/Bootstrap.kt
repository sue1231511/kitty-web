package app.kitty.terminal.runtime

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.util.Log
import com.termux.shared.termux.TermuxBootstrap
import com.termux.shared.termux.TermuxConstants.TERMUX_FILES_DIR
import com.termux.shared.termux.TermuxConstants.TERMUX_HOME_DIR
import com.termux.shared.termux.TermuxConstants.TERMUX_PACKAGE_NAME
import com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR
import com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Adapted from TermuxInstaller. Install offline; the archive owns the apt source and keyring. */
internal object Bootstrap {
    private const val ASSET = "bootstrap-aarch64.zip"
    private const val SECOND_STAGE = "etc/termux/termux-bootstrap/second-stage/termux-bootstrap-second-stage.sh"
    private const val PENDING = ".kitty-install-in-progress"
    private val prefix = TERMUX_PREFIX_DIR
    private val staging = TERMUX_STAGING_PREFIX_DIR
    val login = prefix.resolve("bin/login")
    val home = TERMUX_HOME_DIR

    @Synchronized
    fun prepare(context: Context, status: (String) -> Unit): Array<String> {
        check(context.packageName == TERMUX_PACKAGE_NAME &&
            Files.isSameFile(context.filesDir.toPath(), TERMUX_FILES_DIR.toPath())) {
            "终端需要在主用户的 $TERMUX_PACKAGE_NAME 内部存储中运行"
        }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS) { "终端仅支持 ARM64" }
        TermuxBootstrap.setTermuxPackageManagerAndVariant("apt-android-7")
        TermuxShellEnvironment.init(context)
        Files.createDirectories(home.toPath())
        val environment = TermuxShellEnvironment().getEnvironment(context, false).apply {
            put("PWD", home.path)
            put("TERMUX__UID", Process.myUid().toString())
            put("TERMUX__USER_ID", "0")
            put("ANDROID__BUILD_VERSION_SDK", Build.VERSION.SDK_INT.toString())
        }

        val marker = prefix.resolve(PENDING)
        // Only discard our own incomplete installation. Never merge a new bootstrap
        // into an existing package database or repeat postinst on a configured prefix.
        if (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS)) removeTree(prefix)
        val installing = !Files.exists(prefix.toPath(), NOFOLLOW_LINKS)
        if (installing) {
            status("正在校验终端环境…")
            verify(context)
            status("正在解压终端环境…")
            removeTree(staging)
            check(staging.mkdir()) { "无法创建安装目录" }
            extract(context)
            check(staging.resolve(PENDING).createNewFile())
            Os.rename(staging.path, prefix.path)
        }
        check(login.canExecute() && prefix.resolve("bin/bash").canExecute()) { "终端环境缺少可执行的 login 或 bash" }
        Files.createDirectories(prefix.resolve("tmp").toPath())
        TermuxShellEnvironment.writeEnvironmentToFile(context)
        if (installing) {
            status("正在配置基础软件包…")
            configure(environment)
            Files.delete(marker.toPath())
        }
        return environment.map { (key, value) -> "$key=$value" }.toTypedArray()
    }

    private fun verify(context: Context) {
        val expected = context.assets.open("$ASSET.sha256").bufferedReader().use { it.readText().trim() }
        val digest = MessageDigest.getInstance("SHA-256")
        context.assets.open(ASSET).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val size = input.read(buf)
                if (size < 0) break
                digest.update(buf, 0, size)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual.equals(expected, true)) { "终端安装包 SHA-256 校验失败" }
    }

    private fun destination(name: String): Path {
        val root = staging.toPath()
        val path = root.resolve(name).normalize()
        check(!name.startsWith('/') && path.startsWith(root)) { "无效的安装路径：$name" }
        return path
    }

    private fun extract(context: Context) {
        val links = mutableListOf<Pair<String, Path>>()
        ZipInputStream(context.assets.open(ASSET).buffered(65536)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.removePrefix("./")
                if (name == "SYMLINKS.txt") {
                    zip.bufferedReader().lineSequence().forEach { line ->
                        val parts = line.split('←', limit = 2)
                        check(parts.size == 2 && parts.all { it.isNotEmpty() }) { "安装包中的软链接格式错误" }
                        links.add(parts[0] to destination(parts[1]))
                    }
                    continue
                }
                val path = destination(name)
                if (entry.isDirectory) {
                    Files.createDirectories(path)
                    continue
                }
                Files.createDirectories(path.parent)
                Files.copy(zip, path)
                if (name.startsWith("bin/") || name.startsWith("libexec/") ||
                    name.startsWith("lib/apt/") || name == SECOND_STAGE) {
                    Os.chmod(path.toString(), 0x1c0) // 0700
                }
            }
        }
        check(links.isNotEmpty()) { "安装包缺少 SYMLINKS.txt" }
        // No archive entry may be extracted through a symlink.
        links.forEach { (_, link) -> Files.createDirectories(link.parent) }
        links.forEach { (target, link) -> Os.symlink(target, link.toString()) }
    }

    private fun configure(env: Map<String, String>) {
        val builder = ProcessBuilder(prefix.resolve("bin/bash").path, prefix.resolve(SECOND_STAGE).path)
            .directory(home).redirectErrorStream(true)
        builder.environment().apply { clear(); putAll(env) }
        val process = builder.start()
        try {
            process.outputStream.close()
            var last = ""
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    Log.i("KittyBootstrap", line)
                    if (line.isNotBlank()) last = line.takeLast(240)
                }
            }
            val code = process.waitFor()
            check(code == 0) { "终端二阶段配置失败 ($code)：$last" }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    // File.deleteRecursively follows symlinked directories; a bootstrap has many links.
    private fun removeTree(dir: File) {
        if (!Files.exists(dir.toPath(), NOFOLLOW_LINKS)) return
        Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }
}

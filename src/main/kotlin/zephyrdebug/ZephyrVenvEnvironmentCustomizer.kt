package zephyrdebug

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.jetbrains.cidr.cpp.cmake.workspace.CMakeWorkspace
import com.jetbrains.cidr.cpp.toolchains.CPPEnvironment
import com.jetbrains.cidr.cpp.toolchains.CPPEnvironmentCustomizer
import java.nio.file.Files
import java.nio.file.Path

/**
 * Puts the west Python environment's scripts directory (`bin/` on Linux/macOS, `Scripts\` on Windows) on `PATH`
 * for every process CLion starts with the toolchain environment (CMake, builds, GDB).
 * Zephyr's esp32 runner runs `esptool` from `PATH`, and CLion's West plugin only adds the venv to the `west`
 * processes it starts itself.
 *
 * Works like a toolchain "Environment file": CLion sources the returned script in [CPPEnvironment.prepare]
 * before each process, so it also applies when the project is opened from cache without a CMake reload.
 */
class ZephyrVenvEnvironmentCustomizer : CPPEnvironmentCustomizer {
    private val log = logger<ZephyrVenvEnvironmentCustomizer>()

    override fun getAdditionalEnvironmentFile(project: Project?, environment: CPPEnvironment): String? {
        if (project == null || project.isDisposed) return null
        // Remote toolchains (WSL, SSH, Docker) would need the path inside the remote environment; not supported.
        if (environment.hostMachine.isRemote) return null
        return try {
            val scripts = venvScriptsDir(project) ?: run {
                log.debug { "No west venv found for ${project.name}; PATH not changed" }
                return null
            }
            envFile(scripts).toString().also { log.debug { "Environment file for ${project.name}: $it (adds $scripts to PATH)" } }
        } catch (e: Exception) {
            if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
            log.warn("Could not prepare the west venv environment file", e)
            null
        }
    }

    private fun venvScriptsDir(project: Project): Path? {
        val buildDirs = CMakeWorkspace.getInstance(project).profileInfos.map { it.generationDir.toPath() }
            .ifEmpty { listOfNotNull(project.basePath?.let { Path.of(it, "build") }) }
        return buildDirs
            .filter { ZephyrBuild.isZephyrBuildDir(it) }
            .firstNotNullOfOrNull { pythonScriptsDir(it) }
    }

    /** One small script per scripts directory; the toolset caches the sourced environment per file path. */
    private fun envFile(scripts: Path): Path {
        val dir = Path.of(PathManager.getSystemPath(), "zephyr-debug")
        val hash = Integer.toHexString(scripts.toString().hashCode())
        val file = dir.resolve(if (SystemInfo.isWindows) "west-venv-$hash.bat" else "west-venv-$hash.sh")
        val content = if (SystemInfo.isWindows) "@set \"PATH=$scripts;%PATH%\"\r\n"
        else "export PATH='${scripts.toString().replace("'", "'\\''")}':\"\$PATH\"\n"
        if (!Files.isRegularFile(file) || Files.readString(file) != content) {
            Files.createDirectories(dir)
            Files.writeString(file, content)
            log.info("Wrote $file to put $scripts on PATH")
        }
        return file
    }

    companion object {
        private val PYTHON_KEYS = listOf("WEST_PYTHON", "WEST", "Python3_EXECUTABLE", "PYTHON_EXECUTABLE")

        /** Directory of the Python interpreter Zephyr's CMake recorded in `CMakeCache.txt` (the west venv). */
        fun pythonScriptsDir(buildDir: Path): Path? = pythonExecutable(buildDir)?.parent?.takeIf { Files.isDirectory(it) }

        /** The Python interpreter Zephyr's CMake recorded in `CMakeCache.txt` (the west venv's python). */
        fun pythonExecutable(buildDir: Path): Path? {
            val cache = buildDir.resolve("CMakeCache.txt")
            if (!Files.isRegularFile(cache)) return null
            return pythonExecutable(parseCMakeCache(Files.readAllLines(cache)))
        }

        /** @param cache entries of a `CMakeCache.txt` */
        fun pythonExecutable(cache: Map<String, String>): Path? =
            PYTHON_KEYS.firstNotNullOfOrNull { key ->
                cache[key]?.split(';')?.firstOrNull()?.takeIf { it.isNotBlank() }
            }?.let { Path.of(it) }

        /** `NAME:TYPE=value` lines of a CMakeCache.txt. */
        fun parseCMakeCache(lines: List<String>): Map<String, String> =
            lines.asSequence()
                .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("//") && '=' in it }
                .associate { line ->
                    val (key, value) = line.split('=', limit = 2)
                    key.substringBefore(':') to value
                }
    }
}

package zephyrdebug

import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class OpenOcdInstallException(message: String) : Exception(message)

/**
 * Espressif's OpenOCD fork, installed into the west venv from PyPI (`openocd-esp32`).
 *
 * The Zephyr SDK's OpenOCD lacks the ESP32 support the board configs and the runner's `--gdb-init` commands need
 * (`interface/esp_usb_jtag.cfg`, `esp appimage_offset`, ...). The package's `openocd-esp32` script runs the bundled
 * binary with its own scripts directory.
 */
object OpenOcdEsp32 {
    const val PACKAGE = "openocd-esp32"
    private val LOG = logger<OpenOcdEsp32>()
    private const val INSTALL_TIMEOUT_MINUTES = 5L

    /** Install failures per venv Python, so a failing install isn't retried on every reload. */
    private val failures = ConcurrentHashMap<Path, String>()

    /** `openocd-esp32` next to the venv's Python (`bin/` or `Scripts\`). */
    fun executable(venvPython: Path): Path =
        venvPython.parent.resolve(if (SystemInfo.isWindows) "$PACKAGE.exe" else PACKAGE)

    fun isInstalled(venvPython: Path): Boolean = Files.isRegularFile(executable(venvPython))

    /** Command a user can run to install it by hand. */
    fun manualInstallCommand(venvPython: Path): String = "\"$venvPython\" -m pip install $PACKAGE"

    /**
     * Installs the package into the venv of [venvPython] with pip, or with uv for venvs created by `uv venv`
     * (which have no pip). Returns the `openocd-esp32` executable.
     */
    fun install(venvPython: Path): Path {
        val exe = executable(venvPython)
        if (Files.isRegularFile(exe)) return exe
        failures[venvPython]?.let {
            LOG.info("Not retrying $PACKAGE installation into the venv of $venvPython; it failed before: $it")
            throw OpenOcdInstallException(it)
        }

        val attempts = buildList {
            if (run(listOf(venvPython.toString(), "-m", "pip", "--version"), 30) != null) {
                add(listOf(venvPython.toString(), "-m", "pip", "install", "--disable-pip-version-check", PACKAGE))
            } else {
                val uv = findUv()
                LOG.info("No pip in the venv of $venvPython; uv: ${uv ?: "not found"}")
                uv?.let { add(listOf(it.toString(), "pip", "install", "--python", venvPython.toString(), PACKAGE)) }
            }
        }
        if (attempts.isEmpty()) {
            fail(venvPython, "the venv of $venvPython has neither pip nor uv available")
        }
        for (command in attempts) {
            LOG.info("Installing $PACKAGE: ${command.joinToString(" ")}")
            val output = run(command, INSTALL_TIMEOUT_MINUTES * 60, allowFailure = true)
            if (Files.isRegularFile(exe)) {
                LOG.info("Installed $exe")
                return exe
            }
            LOG.warn("Installing $PACKAGE failed: ${command.joinToString(" ")}\n$output")
        }
        fail(venvPython, "installation failed (see idea.log)")
    }

    private fun fail(venvPython: Path, reason: String): Nothing {
        failures[venvPython] = reason
        throw OpenOcdInstallException(reason)
    }

    /** `uv` from PATH, or from its default install locations (often not on the IDE's PATH when started from a launcher). */
    private fun findUv(): Path? {
        val name = if (SystemInfo.isWindows) "uv.exe" else "uv"
        val home = System.getProperty("user.home")
        val dirs = (System.getenv("PATH") ?: "").split(File.pathSeparatorChar).filter { it.isNotBlank() } +
            listOf("$home/.local/bin", "$home/.cargo/bin")
        return dirs.map { Path.of(it, name) }.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
    }

    /** Runs [command]; returns its output, or null if it failed (unless [allowFailure]) or timed out. */
    private fun run(command: List<String>, timeoutSeconds: Long, allowFailure: Boolean = false): String? {
        LOG.debug { "Running ${command.joinToString(" ")}" }
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            LOG.info("Could not start ${command.first()}: $e")
            return null
        }
        process.outputStream.close()
        val output = StringBuilder()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }
            .apply { isDaemon = true; start() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            LOG.warn("Timed out after $timeoutSeconds s: ${command.joinToString(" ")}")
            return null
        }
        reader.join(5_000)
        return output.toString().takeIf { allowFailure || process.exitValue() == 0 }
    }
}

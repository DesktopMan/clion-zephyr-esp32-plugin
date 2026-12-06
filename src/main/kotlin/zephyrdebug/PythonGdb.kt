package zephyrdebug

import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The Zephyr SDK's plain `*-gdb` has no Python, so CLion's GDB setup (`info pretty-printer`) fails with
 * "Error during python setup". The SDK also ships `*-gdb-py`, linked against a shared libpython of a specific
 * version that isn't bundled. If the west venv's Python provides that library, `*-gdb-py` is used with the
 * environment pointing at it (`PYTHONHOME` + library path). This is checked by actually starting it once.
 */
data class PythonGdb(val executable: String, val env: Map<String, String>) {
    companion object {
        private val LOG = logger<PythonGdb>()
        private val cache = ConcurrentHashMap<Pair<String, Path?>, Result<PythonGdb?>>()

        fun find(gdb: String, venvPython: Path?): PythonGdb? =
            cache.computeIfAbsent(gdb to venvPython) { runCatching { probe(gdb, venvPython) } }
                .onFailure { LOG.info("Python GDB check failed for $gdb", it) }
                .getOrNull()

        /** `.../xtensa-..-gdb` → `.../xtensa-..-gdb-py` (`.exe` kept last on Windows). */
        fun pythonVariant(gdb: String): String =
            if (gdb.endsWith(".exe", ignoreCase = true)) gdb.dropLast(4) + "-py.exe" else "$gdb-py"

        private fun probe(gdb: String, venvPython: Path?): PythonGdb? {
            val gdbPy = pythonVariant(gdb)
            if (!Files.isRegularFile(Path.of(gdbPy))) {
                LOG.info("No $gdbPy; using $gdb (no pretty printers)")
                return null
            }
            // Already working as is (e.g. libpython installed system-wide)?
            if (works(gdbPy, emptyMap())) {
                LOG.info("Using $gdbPy (Python works without extra environment)")
                return PythonGdb(gdbPy, emptyMap())
            }
            if (venvPython == null || !Files.isRegularFile(venvPython)) {
                LOG.info("$gdbPy needs a libpython and the west venv Python is unknown; using $gdb (no pretty printers)")
                return null
            }
            val (home, libDir) = run(
                listOf(venvPython.toString(), "-I", "-c",
                    "import sys, sysconfig; print(sys.base_prefix); print(sysconfig.get_config_var('LIBDIR') or '')"),
                emptyMap(),
            )?.lines()?.map { it.trim() }?.takeIf { it.size >= 2 && it[0].isNotEmpty() } ?: run {
                LOG.info("Could not query Python home from $venvPython; using $gdb (no pretty printers)")
                return null
            }
            val env = buildMap {
                put("PYTHONHOME", home)
                when {
                    SystemInfo.isWindows -> put("PATH", home + ";" + (System.getenv("PATH") ?: ""))
                    SystemInfo.isMac -> put("DYLD_LIBRARY_PATH", libDir.ifEmpty { "$home/lib" })
                    else -> put("LD_LIBRARY_PATH", libDir.ifEmpty { "$home/lib" })
                }
            }
            if (!works(gdbPy, env)) {
                LOG.info("$gdbPy doesn't start with the Python of $venvPython; using $gdb (no pretty printers)")
                return null
            }
            LOG.info("Using $gdbPy with Python from $home")
            return PythonGdb(gdbPy, env)
        }

        private fun works(gdbPy: String, env: Map<String, String>) =
            run(listOf(gdbPy, "-nx", "-batch", "-ex", "python print('zephyr-py-ok')"), env)
                ?.contains("zephyr-py-ok") == true

        private fun run(command: List<String>, env: Map<String, String>): String? {
            LOG.debug { "Running ${command.joinToString(" ")} (env $env)" }
            val process = ProcessBuilder(command).redirectErrorStream(true).apply { environment().putAll(env) }.start()
            process.outputStream.close()
            val output = process.inputStream.bufferedReader().readText()
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                LOG.info("Timed out: ${command.joinToString(" ")}")
                return null
            }
            if (process.exitValue() != 0) {
                LOG.debug { "Exit code ${process.exitValue()}: ${command.joinToString(" ")}\n$output" }
                return null
            }
            return output
        }
    }
}

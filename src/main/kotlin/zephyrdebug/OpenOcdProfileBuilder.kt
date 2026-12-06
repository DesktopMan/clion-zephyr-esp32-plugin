package zephyrdebug

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class ProfileGenerationException(message: String) : Exception(message)

data class GeneratedProfile(
    val id: String,
    val name: String,
    /** Full entry for the `debug-profiles` array of `.idea/debug-profiles*.json`. */
    val json: JsonObject,
    val elfFile: Path,
    /** GDB client executable (with its extra environment, if any). */
    val gdb: String,
    val serverCommandLine: List<String>,
    val connectionScript: List<String>,
    /** OpenOCD's Tcl RPC port, used to shut it down cleanly. */
    val tclPort: Int? = null,
)

/**
 * Builds a CLion `generic-gdbserver` debug profile ("GDB Server" tile) from `runners.yaml`, reproducing what
 * Zephyr's `scripts/west_commands/runners/openocd.py` does for `west debugserver` (server side) and
 * `west debug` (GDB client side).
 */
object OpenOcdProfileBuilder {
    const val PROFILE_TYPE = "generic-gdbserver"
    private const val RUNNER = "openocd"
    private const val DEFAULT_TCL_PORT = "6333"
    private const val DEFAULT_TELNET_PORT = "4444"
    private const val DEFAULT_GDB_PORT = "3333"
    private const val DEFAULT_TARGET_HANDLE = "_TARGETNAME"
    private const val DEFAULT_RESET_HALT_CMD = "reset init"

    /** Stable id per build directory so that regenerating (e.g. after a board change) updates the same profile. */
    fun profileId(buildDir: Path): String =
        UUID.nameUUIDFromBytes("zephyr-debug:${buildDir.toAbsolutePath().normalize()}".toByteArray()).toString()

    /**
     * @param dotConfig parsed `build/zephyr/.config`
     * @param pythonGdb replaces the GDB client from `runners.yaml` by a Python-enabled one (see [PythonGdb])
     * @param openocdEsp32 replaces `config.openocd` (the Zephyr SDK's OpenOCD) and its `config.openocd_search`
     *   scripts dir by Espressif's OpenOCD (see [OpenOcdEsp32])
     */
    fun build(
        runners: RunnersYaml,
        buildDir: Path,
        dotConfig: Map<String, String>,
        openocdEsp32: Path? = null,
        pythonGdb: (gdb: String) -> PythonGdb? = { null },
    ): GeneratedProfile {
        val runner = runners.debugRunner
            ?: throw ProfileGenerationException("runners.yaml has no debug-runner")
        if (runner != RUNNER) {
            throw ProfileGenerationException("debug runner '$runner' is not supported (only '$RUNNER')")
        }
        val args = RunnerArgs.parse(runners.runnerArgs(RUNNER))

        // run_common.py: config(attr) = command line value or runners.yaml config value
        val openocd = openocdEsp32?.toString() ?: args.last("--openocd") ?: runners.configString("openocd")
            ?: throw ProfileGenerationException("runners.yaml has no config.openocd")
        val runnerGdb = args.last("--gdb") ?: runners.configString("gdb")
            ?: throw ProfileGenerationException("runners.yaml has no config.gdb")
        val withPython = pythonGdb(runnerGdb)
        val gdb = withPython?.executable ?: runnerGdb
        val tclPort = args.last("--tcl-port") ?: DEFAULT_TCL_PORT
        // The SDK's scripts dir belongs to the SDK's OpenOCD; openocd-esp32 brings its own.
        val openocdSearch = args.all("--openocd-search").ifEmpty {
            if (openocdEsp32 != null) emptyList() else runners.configList("openocd_search")
        }
        val boardDir = runners.configString("board_dir")
            ?: throw ProfileGenerationException("runners.yaml has no config.board_dir")
        val elfFile = buildDir.resolve("zephyr").resolve(runners.configString("elf_file") ?: "zephyr.elf")

        // --- OpenOCD server: OpenOcdBinaryRunner.__init__ + do_debugserver ---
        val support = Path.of(boardDir, "support")
        val configs = args.all("--config").ifEmpty {
            val default = support.resolve("openocd.cfg")
            if (Files.exists(default)) listOf(default.toString()) else emptyList()
        }
        val server = mutableListOf(openocd)
        if (Files.exists(support)) server += listOf("-s", support.toString())
        for (cfg in configs) {
            val dir = Path.of(cfg).parent
            if (Files.exists(Path.of(cfg)) && dir != null && !sameFile(dir, support)) server += listOf("-s", dir.toString())
        }
        for (p in openocdSearch) server += listOf("-s", p)
        for (cfg in configs) server += listOf("-f", cfg)
        server += listOf(
            "-c", "tcl_port $tclPort",
            "-c", "telnet_port ${args.last("--telnet-port") ?: DEFAULT_TELNET_PORT}",
            "-c", "gdb_port ${args.last("--gdb-port") ?: DEFAULT_GDB_PORT}",
        )
        for (cmd in args.all("--cmd-pre-init")) server += listOf("-c", cmd)
        if (dotConfig["CONFIG_DEBUG_THREAD_INFO"] == "y") {
            // openocd.py additionally requires OpenOCD > 0.11.0; every SDK/vendor build in use today satisfies that.
            val handle = args.last("--target-handle") ?: DEFAULT_TARGET_HANDLE
            server += listOf("-c", "\$$handle configure -rtos Zephyr")
        }
        if (!args.has("--no-init")) server += listOf("-c", "init")
        if (!args.has("--no-targets")) server += listOf("-c", "targets")
        server += listOf("-c", args.last("--cmd-reset-halt") ?: DEFAULT_RESET_HALT_CMD)

        // --- GDB client: do_attach_debug_rtt('debug') ---
        // Flashing is done by the run configuration's `flash` build target, so `-ex load` is not repeated here.
        val gdbPort = args.last("--gdb-client-port") ?: args.last("--gdb-port") ?: DEFAULT_GDB_PORT
        val connectionScript = listOf("target extended-remote :$gdbPort") + args.all("--gdb-init")

        val buildName = buildDir.fileName?.toString()
        val name = "ESP32 plugin" + if (buildName != null && buildName != "build") " [$buildName]" else ""
        val id = profileId(buildDir)

        val json = buildJsonObject {
            put("id", id)
            put("type", PROFILE_TYPE)
            put("name", name)
            putJsonObject("server") {
                put("isEnabled", true)
                put("executable", server.first())
                putJsonArray("arguments") { server.drop(1).forEach { add(it) } }
                put("workingDir", buildDir.toString())
            }
            putJsonObject("device") {
                put("download", "never")
                put("isResetBeforeLoad", false)
                put("isResetAfterLoad", false)
            }
            putJsonObject("gdb") {
                put("executable", gdb)
                if (withPython != null) putJsonObject("env") { withPython.env.forEach { (k, v) -> put(k, v) } }
                put("persistentSession", true)
                put("gdbRemoteString", "tcp:localhost:$gdbPort")
                putJsonArray("customConnectionScript") { connectionScript.forEach { add(it) } }
            }
        }
        return GeneratedProfile(id, name, json, elfFile, withPython?.let { "$gdb (env ${it.env})" } ?: gdb, server, connectionScript, tclPort.toIntOrNull())
    }

    /** Parses a Kconfig `.config` file (`CONFIG_X=value`, strings unquoted). */
    fun parseDotConfig(text: String): Map<String, String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("CONFIG_") && '=' in it }
            .associate { line ->
                val (k, v) = line.split('=', limit = 2)
                k to v.removeSurrounding("\"")
            }

    private fun sameFile(a: Path, b: Path): Boolean =
        try {
            Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b)
        } catch (_: Exception) {
            a.normalize() == b.normalize()
        }
}

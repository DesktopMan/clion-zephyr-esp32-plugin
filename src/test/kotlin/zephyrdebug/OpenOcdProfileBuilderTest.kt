package zephyrdebug

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class OpenOcdProfileBuilderTest {
    private fun resource(name: String) = javaClass.getResource("/blinky/$name")!!.readText()

    private val runners = RunnersYaml.parse(resource("runners.yaml"))
    private val dotConfig = OpenOcdProfileBuilder.parseDotConfig(resource("dot-config"))
    private val buildDir = Path.of("/work/blinky/build")
    private val board = runners.configString("board_dir")!!
    private val sdkScripts = runners.configList("openocd_search").single()

    @Test
    fun parsesRunnersYaml() {
        assertEquals("openocd", runners.debugRunner)
        assertEquals("esp32", runners.flashRunner)
        assertTrue(runners.configString("gdb")!!.endsWith("xtensa-espressif_esp32s3_zephyr-elf-gdb"))
        assertEquals(listOf("--file-type=bin", "--flash-address=0x0"),
            runners.runnerArgs("openocd").filter { it.startsWith("--f") })
    }

    @Test
    fun runnerArgsLastWinsAndAppends() {
        val args = RunnerArgs.parse(runners.runnerArgs("openocd"))
        assertEquals("program_esp", args.last("--cmd-load"))
        assertEquals("bin", args.last("--file-type"))
        assertEquals("0x0", args.last("--flash-address"))
        assertTrue(args.has("--no-halt"))
        assertFalse(args.bool("--load", default = true))
        assertEquals(5, args.all("--gdb-init").size)
    }

    @Test
    fun serverAndGdbFromRunnersYaml() {
        val profile = OpenOcdProfileBuilder.build(runners, buildDir, dotConfig)
        // Board dirs only exist on the dev machine; without them support dir / default cfg are skipped (as in openocd.py).
        val supportExists = Files.exists(Path.of(board, "support"))
        val expected = buildList {
            add(runners.configString("openocd")!!)
            if (supportExists) addAll(listOf("-s", "$board/support"))
            addAll(listOf("-s", sdkScripts))
            if (supportExists) addAll(listOf("-f", "$board/support/openocd.cfg"))
            addAll(listOf("-c", "tcl_port 6333", "-c", "telnet_port 4444", "-c", "gdb_port 3333",
                "-c", "\$_TARGETNAME_0 configure -rtos Zephyr", "-c", "init", "-c", "reset init"))
        }
        assertEquals(expected, profile.serverCommandLine)
        assertEquals(
            listOf(
                "target extended-remote :3333",
                "set remote hardware-watchpoint-limit 2",
                "maintenance flush register-cache",
                "mon esp appimage_offset 0x0",
                "mon reset halt",
                "thb main",
            ),
            profile.connectionScript,
        )
        assertEquals(buildDir.resolve("zephyr/zephyr.elf"), profile.elfFile)
        assertEquals("ESP32: blinky", profile.name)

        val json = profile.json
        assertEquals("generic-gdbserver", json["type"]!!.jsonPrimitive.content)
        val gdb = json["gdb"]!!.jsonObject
        assertEquals(runners.configString("gdb"), gdb["executable"]!!.jsonPrimitive.content)
        assertEquals("tcp:localhost:3333", gdb["gdbRemoteString"]!!.jsonPrimitive.content)
        assertEquals(6, gdb["customConnectionScript"]!!.jsonArray.size)
        assertEquals("never", json["device"]!!.jsonObject["download"]!!.jsonPrimitive.content)
    }

    @Test
    fun openocdEsp32ReplacesSdkOpenocdAndScripts() {
        val esp = Path.of("/ws/.venv/bin/openocd-esp32")
        val server = OpenOcdProfileBuilder.build(runners, buildDir, dotConfig, openocdEsp32 = esp).serverCommandLine
        assertEquals(esp.toString(), server.first())
        assertFalse(sdkScripts in server)
    }

    @Test
    fun unsupportedRunnerFails() {
        val jlink = runners.copy(debugRunner = "jlink")
        val e = runCatching { OpenOcdProfileBuilder.build(jlink, buildDir, dotConfig) }.exceptionOrNull()
        assertTrue(e is ProfileGenerationException)
    }

    @Test
    fun missingGdbFails() {
        val noGdb = runners.copy(config = runners.config - "gdb")
        assertTrue(runCatching { OpenOcdProfileBuilder.build(noGdb, buildDir, dotConfig) }.exceptionOrNull()
            is ProfileGenerationException)
    }

    @Test
    fun stableIdPerBuildDir() {
        assertEquals(OpenOcdProfileBuilder.profileId(buildDir), OpenOcdProfileBuilder.profileId(Path.of("/work/blinky/./build")))
    }

    @Test
    fun jsonMergeKeepsOtherProfilesAndIsIdempotent() {
        val other = """{"debug-profiles": [{"id": "x", "type": "gdb", "name": "Custom GDB", "executable": "/usr/bin/gdb"}]}"""
        val profile = OpenOcdProfileBuilder.build(runners, buildDir, dotConfig).json
        val merged = DebugProfilesJson.upsert(other, profile)!!
        assertTrue(merged.contains("Custom GDB"))
        assertTrue(merged.contains(profile["id"]!!.jsonPrimitive.content))
        assertNull(DebugProfilesJson.upsert(merged, profile))

        val removed = DebugProfilesJson.remove(merged, profile["id"]!!.jsonPrimitive.content)!!
        assertFalse(removed.contains("generic-gdbserver"))
        assertTrue(removed.contains("Custom GDB"))
        assertNull(DebugProfilesJson.remove(removed, "missing"))
    }

    @Test
    fun jsonCreatesFile() {
        val profile: JsonObject = OpenOcdProfileBuilder.build(runners, buildDir, dotConfig).json
        val created = DebugProfilesJson.upsert(null, profile)!!
        assertTrue(created.startsWith("{\n  \"debug-profiles\": ["))
    }

    @Test
    fun cmakeCacheWestPython() {
        val entries = ZephyrVenvEnvironmentCustomizer.parseCMakeCache(listOf(
            "# comment", "//help", "WEST_PYTHON:UNINITIALIZED=/ws/.venv/bin/python3",
            "WEST:INTERNAL=/ws/.venv/bin/python3;-m;west",
        ))
        assertEquals("/ws/.venv/bin/python3", entries["WEST_PYTHON"])
        assertEquals("/ws/.venv/bin/python3;-m;west", entries["WEST"])
    }

    @Test
    fun pythonGdbReplacesClientAndSetsEnv() {
        assertEquals("/sdk/bin/x-gdb-py", PythonGdb.pythonVariant("/sdk/bin/x-gdb"))
        assertEquals("C:\\sdk\\x-gdb-py.exe", PythonGdb.pythonVariant("C:\\sdk\\x-gdb.exe"))
        val py = PythonGdb("/sdk/bin/x-gdb-py", mapOf("PYTHONHOME" to "/py"))
        val gdb = OpenOcdProfileBuilder.build(runners, buildDir, dotConfig) { py }.json["gdb"]!!.jsonObject
        assertEquals("/sdk/bin/x-gdb-py", gdb["executable"]!!.jsonPrimitive.content)
        assertEquals("/py", gdb["env"]!!.jsonObject["PYTHONHOME"]!!.jsonPrimitive.content)
    }
}

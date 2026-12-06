package zephyrdebug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class SysbuildTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val domainsText = javaClass.getResource("/sysbuild/domains.yaml")!!.readText()
    private val runnersText = javaClass.getResource("/blinky/runners.yaml")!!.readText()

    @Test
    fun parsesDomainsYaml() {
        val domains = Domains.parse(domainsText)
        assertEquals("sysbuild-ipm-esp32", domains.default)
        assertEquals(listOf("sysbuild-ipm-esp32", "mcuboot", "ipm_esp32_remote"), domains.domains.map { it.first })
        assertEquals("/work/ipm/build/mcuboot", domains.domains[1].second)
        assertEquals(listOf("mcuboot", "sysbuild-ipm-esp32", "ipm_esp32_remote"), domains.flashOrder)
    }

    @Test
    fun detectsSysbuildAndPlainBuilds() {
        val build = tmp.newFolder("build").toPath()
        assertNull(ZephyrBuild.detect(build))

        // Plain build: runners.yaml directly below the build dir.
        write(build.resolve(RunnersYaml.RELATIVE_PATH), runnersText)
        val plain = ZephyrBuild.detect(build)!!
        assertFalse(plain.isSysbuild)
        // Named after the application's source dir, as sysbuild names its default image.
        assertEquals(listOf(ZephyrImage(build.parent.fileName.toString(), build, true)), plain.images)

        // Sysbuild: domains.yaml wins; build_dir entries pointing elsewhere fall back to <build>/<domain>.
        write(build.resolve(ZephyrBuild.DOMAINS_YAML), domainsText)
        val sysbuild = ZephyrBuild.detect(build)!!
        assertTrue(sysbuild.isSysbuild)
        assertEquals(build.resolve("sysbuild-ipm-esp32"), sysbuild.defaultImage.buildDir)
        assertEquals(listOf("sysbuild-ipm-esp32", "mcuboot", "ipm_esp32_remote"), sysbuild.images.map { it.name })
        assertEquals(1, sysbuild.images.count { it.isDefault })
        assertTrue(ZephyrBuild.isZephyrBuildDir(build))
    }

    @Test
    fun existingDomainBuildDirsAreUsed() {
        val build = tmp.newFolder("b").toPath()
        val elsewhere = tmp.newFolder("elsewhere").toPath()
        val text = "default: app\ndomains:\n  - name: app\n    build_dir: ${elsewhere.toString().replace('\\', '/')}\n"
        assertEquals(elsewhere.normalize(), ZephyrBuild.fromDomains(build, Domains.parse(text)).defaultImage.buildDir)
    }

    @Test
    fun profileIdsAndNamesPerImage() {
        val build = ZephyrBuild.fromDomains(Path.of("/work/ipm/build"), Domains.parse(domainsText))
        val app = build.defaultImage
        val mcuboot = build.images.single { it.name == "mcuboot" }
        // The default image keeps the build dir's id, as for a plain build, so switching to sysbuild keeps the profile.
        assertEquals(OpenOcdProfileBuilder.profileId(build.buildDir), OpenOcdProfileBuilder.profileId(build, app))
        assertEquals(OpenOcdProfileBuilder.profileId(mcuboot.buildDir), OpenOcdProfileBuilder.profileId(build, mcuboot))
        assertNotEquals(OpenOcdProfileBuilder.profileId(build, app), OpenOcdProfileBuilder.profileId(build, mcuboot))

        assertEquals("ESP32: mcuboot", OpenOcdProfileBuilder.configurationName("mcuboot"))
        assertEquals("ESP32: mcuboot", OpenOcdProfileBuilder.profileName(build.buildDir, "mcuboot"))
        assertEquals("ESP32: blinky [build-s3]", OpenOcdProfileBuilder.profileName(Path.of("/w/build-s3"), "blinky"))

        val profile = OpenOcdProfileBuilder.build(
            RunnersYaml.parse(runnersText), mcuboot.buildDir, emptyMap(),
            id = OpenOcdProfileBuilder.profileId(build, mcuboot), name = "ESP32: mcuboot",
        )
        assertEquals(mcuboot.buildDir.resolve("zephyr/zephyr.elf"), profile.elfFile)
        assertEquals("ESP32: mcuboot", profile.name)
    }

    @Test
    fun plainBuildAppNameFromCMakeCache() {
        assertEquals("blinky", ZephyrBuild.appName(mapOf("APPLICATION_SOURCE_DIR" to "D:/ws/samples/blinky")))
        assertEquals("app", ZephyrBuild.appName(mapOf("CMAKE_HOME_DIRECTORY" to "/ws/app/")))
        assertNull(ZephyrBuild.appName(emptyMap()))
    }

    @Test
    fun imageDirOfSysbuildResolvesToWholeBuild() {
        // CLion's West integration in sysbuild mode uses build/<default image> as the CMake generation dir.
        val build = tmp.newFolder("sb").toPath()
        val app = build.resolve("app")
        write(app.resolve(RunnersYaml.RELATIVE_PATH), runnersText)
        write(build.resolve("mcuboot").resolve(RunnersYaml.RELATIVE_PATH), runnersText)
        val text = """
            default: app
            build_dir: $build
            domains:
              - name: app
                build_dir: $app
              - name: mcuboot
                build_dir: ${build.resolve("mcuboot")}
        """.trimIndent()
        write(build.resolve(ZephyrBuild.DOMAINS_YAML), text.replace('\\', '/'))

        val detected = ZephyrBuild.detect(app)!!
        assertTrue(detected.isSysbuild)
        assertEquals(build.toAbsolutePath().normalize(), detected.buildDir)
        assertEquals(listOf("app", "mcuboot"), detected.images.map { it.name })

        // A dir next to a sysbuild build that isn't one of its domains stays a plain build.
        val other = build.resolve("other")
        write(other.resolve(RunnersYaml.RELATIVE_PATH), runnersText)
        assertFalse(ZephyrBuild.detect(other)!!.isSysbuild)
    }

    @Test
    fun sysbuildHintBuildOptions() {
        assertNull(SysbuildHint.explicitSysbuild(""))
        assertNull(SysbuildHint.explicitSysbuild("-p always"))
        assertEquals(true, SysbuildHint.explicitSysbuild("--sysbuild"))
        assertEquals(false, SysbuildHint.explicitSysbuild("--sysbuild --no-sysbuild"))
        assertEquals("--sysbuild", SysbuildHint.withSysbuild(""))
        assertEquals("-p always --sysbuild", SysbuildHint.withSysbuild(" -p always --no-sysbuild"))

        val app = tmp.newFolder("app").toPath()
        assertFalse(SysbuildHint.wantsSysbuild(app))
        write(app.resolve("sysbuild.conf"), "SB_CONFIG_BOOTLOADER_MCUBOOT=y\n")
        assertTrue(SysbuildHint.wantsSysbuild(app))
    }

    @Test
    fun westFlashCommandLines() {
        val build = Path.of("/work/ipm/build")
        val python = Path.of("/ws/.venv/bin/python3")
        val (cmakeBuild, flash) = WestFlash.commandLines(
            build,
            mapOf("WEST_PYTHON" to python.toString(), "ZEPHYR_BASE" to "/ws/zephyr", "CMAKE_COMMAND" to "/opt/cmake"),
            inheritedPath = "/usr/bin",
        )
        assertEquals("/opt/cmake", cmakeBuild.exePath)
        assertEquals(listOf("--build", build.toString()), cmakeBuild.parametersList.list)
        assertEquals(python.toString(), flash.exePath)
        assertEquals(listOf("-m", "west", "flash", "--no-rebuild", "-d", build.toString()), flash.parametersList.list)
        for (cmd in listOf(cmakeBuild, flash)) {
            assertEquals(build.toFile(), cmd.workDirectory)
            assertEquals("${python.parent}${File.pathSeparator}/usr/bin", cmd.environment["PATH"])
            assertEquals("/ws/zephyr", cmd.environment["ZEPHYR_BASE"])
        }

        val noPython = runCatching { WestFlash.commandLines(build, mapOf("CMAKE_COMMAND" to "/opt/cmake"), null) }.exceptionOrNull()
        assertTrue(noPython is WestFlashException)
    }

    private fun write(file: Path, text: String) {
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }
}

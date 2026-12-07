package zephyrdebug

import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.jetbrains.cidr.cpp.cmake.workspace.CMakeWorkspace
import com.jetbrains.cidr.cpp.execution.CMakeAppRunConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Icon

private val LOG = logger<WestFlashBeforeRunTaskProvider>()

/**
 * Flashing a west build dir, as `west flash` does:
 * 1. `<cmake> --build <build dir>` (`CMAKE_COMMAND` from its `CMakeCache.txt`). For a plain build the run
 *    configuration's build step already did this, so it's a no-op. For sysbuild it builds all images: CLion's model
 *    (and build step) only covers the default image.
 * 2. `ZEPHYR_BASE=<zephyr> <venv python> -m west flash --no-rebuild -d <build dir>`, with the venv's scripts dir
 *    (esptool) first on `PATH`. For sysbuild, west flashes every image of `domains.yaml` in `flash_order`.
 *
 * The build step uses CMake from the cache instead of letting west rebuild, which would need `cmake` on `PATH`.
 */
object WestFlash {
    /** @param inheritedPath the `PATH` the IDE was started with */
    fun commandLines(buildDir: Path, cache: Map<String, String>, inheritedPath: String?): List<GeneralCommandLine> {
        val python = ZephyrVenvEnvironmentCustomizer.pythonExecutable(cache)
            ?: throw WestFlashException("$buildDir/CMakeCache.txt records no west Python (WEST_PYTHON)")
        val cmake = cache["CMAKE_COMMAND"]?.takeIf { it.isNotBlank() }
            ?: throw WestFlashException("$buildDir/CMakeCache.txt records no CMAKE_COMMAND")
        val zephyrBase = cache["ZEPHYR_BASE"]?.takeIf { it.isNotBlank() }
        val path = listOfNotNull(python.parent?.toString(), inheritedPath?.takeIf { it.isNotEmpty() })
            .joinToString(File.pathSeparator)
        val environment = buildMap {
            put("PATH", path)
            // Lets west find the workspace (and its Zephyr) also for build dirs outside of it.
            if (zephyrBase != null) put("ZEPHYR_BASE", zephyrBase)
            // Show esptool's progress as it happens.
            put("PYTHONUNBUFFERED", "1")
        }
        return listOf(
            GeneralCommandLine(cmake, "--build", buildDir.toString()),
            GeneralCommandLine(python.toString(), "-m", "west", "flash", "--no-rebuild", "-d", buildDir.toString()),
        ).map {
            it.withWorkingDirectory(buildDir)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
                .withEnvironment(environment)
        }
    }

    /** @param dir the CMake generation dir: a plain build dir, or (CLion's West sysbuild mode) a sysbuild image dir */
    fun commandLines(dir: Path): List<GeneralCommandLine> {
        val buildDir = ZephyrBuild.detect(dir)?.buildDir ?: dir
        val cache = buildDir.resolve("CMakeCache.txt")
        if (!Files.isRegularFile(cache)) throw WestFlashException("$buildDir is not configured (no CMakeCache.txt)")
        return commandLines(buildDir, ZephyrVenvEnvironmentCustomizer.parseCMakeCache(Files.readAllLines(cache)), System.getenv("PATH"))
    }
}

class WestFlashException(message: String) : Exception(message)

class WestFlashBeforeRunTask : BeforeRunTask<WestFlashBeforeRunTask>(WestFlashBeforeRunTaskProvider.ID) {
    init {
        isEnabled = true
    }
}

/**
 * The run configuration's "west flash" before-launch step. Output goes to the [TOOL_WINDOW_ID] tool window;
 * a failure stops the launch.
 */
class WestFlashBeforeRunTaskProvider : BeforeRunTaskProvider<WestFlashBeforeRunTask>() {
    override fun getId(): Key<WestFlashBeforeRunTask> = ID
    override fun getName() = "West flash"
    override fun getIcon(): Icon = AllIcons.Actions.Upload
    override fun getDescription(task: WestFlashBeforeRunTask) = "Flash with west flash"

    /** Not offered for new configurations; the plugin adds it to its own run configuration. */
    override fun createTask(runConfiguration: RunConfiguration): WestFlashBeforeRunTask? =
        if (runConfiguration is CMakeAppRunConfiguration) WestFlashBeforeRunTask().apply { isEnabled = false } else null

    override fun canExecuteTask(configuration: RunConfiguration, task: WestFlashBeforeRunTask) =
        configuration is CMakeAppRunConfiguration

    override fun executeTask(
        context: DataContext,
        configuration: RunConfiguration,
        environment: ExecutionEnvironment,
        task: WestFlashBeforeRunTask,
    ): Boolean {
        val project = environment.project
        val buildDir = buildDir(project, configuration, environment) ?: run {
            fail(project, "west flash: no Zephyr build dir found for the CMake profile of '${configuration.name}'")
            return false
        }
        val commandLines = try {
            WestFlash.commandLines(buildDir)
        } catch (e: WestFlashException) {
            fail(project, "west flash: ${e.message}")
            return false
        }
        val console = project.service<Esp32Console>()
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.show()
        }
        val start = System.currentTimeMillis()
        var released = emptyList<FlashPortGuard.Released>()
        for ((index, commandLine) in commandLines.withIndex()) {
            // Before `west flash` (after the build): esptool needs the serial port to itself.
            if (index == commandLines.lastIndex) released = FlashPortGuard.releaseAll(project)
            // Logged at INFO, so it also appears in the tool window above the command's output.
            LOG.info("Running ${commandLine.commandLineString}")
            val exitCode = try {
                runBlocking {
                    withBackgroundProgress(project, "west flash", cancellable = true) { run(commandLine, console) }
                }
            } catch (_: CancellationException) {
                console.print("Cancelled\n", true)
                return false
            } catch (e: Exception) {
                fail(project, "Could not start ${commandLine.exePath}: ${e.message}")
                return false
            }
            if (exitCode != 0) {
                fail(project, "${commandLine.commandLineString} failed (exit code $exitCode); see the $TOOL_WINDOW_ID tool window")
                return false
            }
        }
        // esptool's last line is "Hard resetting via RTS pin...", which reads as if it's still busy.
        LOG.info("Flashed successfully in ${"%.1f".format((System.currentTimeMillis() - start) / 1000.0)} s")
        // Failed or cancelled flashes leave the ports closed. Restoring waits for the port, so don't hold up the launch.
        if (released.isNotEmpty()) {
            ApplicationManager.getApplication().executeOnPooledThread {
                for (r in released) {
                    try {
                        r.restore()
                    } catch (e: Exception) {
                        LOG.warn("Could not reopen serial ports after flashing", e)
                    }
                }
            }
        }
        return true
    }

    /** Runs the process until it exits; cancelling the progress kills it. */
    private suspend fun run(commandLine: GeneralCommandLine, console: Esp32Console): Int {
        val handler = OSProcessHandler(commandLine)
        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                if (outputType != ProcessOutputType.SYSTEM) console.print(event.text, outputType == ProcessOutputType.STDERR)
            }
        })
        handler.startNotify()
        try {
            while (!handler.waitFor(50)) delay(50)
        } catch (e: CancellationException) {
            handler.destroyProcess()
            throw e
        }
        return handler.exitCode ?: -1
    }

    /** The CMake profile the launch builds with (the active execution target), else the configuration's. */
    private fun buildDir(project: Project, configuration: RunConfiguration, environment: ExecutionEnvironment): Path? {
        val infos = CMakeWorkspace.getInstance(project).profileInfos
        val targetProfile = environment.executionTarget.id.takeIf { it.startsWith(CMAKE_TARGET_PREFIX) }?.removePrefix(CMAKE_TARGET_PREFIX)
        val configProfile = (configuration as? CMakeAppRunConfiguration)?.targetAndConfigurationData?.configurationName
        val info = infos.firstOrNull { it.profile.name == targetProfile }
            ?: infos.firstOrNull { it.profile.name == configProfile }
            ?: infos.singleOrNull()
        val dir = info?.generationDir?.toPath()?.toAbsolutePath()?.normalize()
            ?: project.basePath?.let { Path.of(it, "build") }
        return dir?.takeIf { ZephyrBuild.isZephyrBuildDir(it) }
    }

    private fun fail(project: Project, message: String) {
        LOG.warn(message)
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(message, NotificationType.ERROR)
            .notify(project)
    }

    companion object {
        val ID: Key<WestFlashBeforeRunTask> = Key.create("ZephyrWestFlash")
        const val CMAKE_TARGET_PREFIX = "CMakeBuildProfile:"
    }
}

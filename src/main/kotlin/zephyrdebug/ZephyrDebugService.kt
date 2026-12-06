package zephyrdebug

import com.intellij.cidr.debugger.profiles.CidrDebugProfileManager
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.jetbrains.cidr.cpp.cmake.workspace.CMakeWorkspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path

private val LOG = logger<ZephyrDebugService>()

/**
 * Regenerates the Zephyr debug profiles (and the matching run configuration) from `build/zephyr/runners.yaml`,
 * or for sysbuild builds from each image's `runners.yaml` listed in `build/domains.yaml`.
 * Triggered after every CMake/West reload, which also happens when the board is changed.
 */
@Service(Service.Level.PROJECT)
class ZephyrDebugService(private val project: Project, private val scope: CoroutineScope) {
    private val mutex = Mutex()
    private val lastProblem = HashMap<Path, String?>()
    private val tclPorts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    init {
        Esp32LogForwarder.install()
    }

    fun scheduleRegenerate(reason: String) {
        LOG.debug { "Regeneration scheduled ($reason)" }
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                try {
                    LOG.info("Regenerating Zephyr debug profiles ($reason)")
                    regenerate()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    LOG.warn("Failed to generate Zephyr debug profile", e)
                }
            }
        }
    }

    private suspend fun regenerate() {
        val localJson = debugProfilesFile() ?: run {
            LOG.debug("Project has no base path; nothing to do")
            return
        }
        val buildDirs = buildDirs()
        LOG.debug("Build dirs: ${buildDirs.joinToString { (dir, name) -> "$dir (CMake profile ${name ?: "none"})" }}")
        val wanted = HashSet<String>()
        // Stale configurations are only removed if every Zephyr build dir's configurations could be updated.
        var allSynced = true
        for ((buildDir, cmakeProfileName) in buildDirs) {
            val build = try {
                ZephyrBuild.detect(buildDir)
            } catch (e: Exception) {
                reportProblem(buildDir, "Could not read ${buildDir.resolve(ZephyrBuild.DOMAINS_YAML)}: ${e.message}")
                continue
            } ?: run {
                LOG.debug("No ${ZephyrBuild.DOMAINS_YAML} or ${RunnersYaml.RELATIVE_PATH} in $buildDir (not a Zephyr build dir, or not configured yet); skipped")
                continue
            }
            if (!build.isSysbuild) {
                try {
                    SysbuildHint.check(project, build, cmakeProfileName)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    LOG.warn("Could not check whether ${build.buildDir} should use sysbuild", e)
                }
            } else {
                LOG.info("Sysbuild build $buildDir: images ${build.images.joinToString { it.name + if (it.isDefault) " (default)" else "" }}")
            }
            val images = build.images.mapNotNull { image ->
                generateImageProfile(localJson, build, image)?.let { ZephyrRunConfigUpdater.ImageRun(image, it) }
            }
            if (images.isEmpty()) {
                allSynced = false
                continue
            }
            val start = System.currentTimeMillis()
            val loaded = images.filter { awaitProfileLoaded(it.profile.id) }
            for (missing in images - loaded.toSet()) {
                LOG.warn("CLion did not pick up debug profile ${missing.profile.id} from $localJson")
            }
            LOG.debug { "CLion loaded ${loaded.size} debug profile(s) after ${System.currentTimeMillis() - start} ms" }
            val done = withContext(Dispatchers.EDT) { ZephyrRunConfigUpdater.update(project, loaded, cmakeProfileName) }
            if (done) {
                wanted += loaded.map { it.name }
            } else {
                allSynced = false
                LOG.info("CMake model not loaded yet; run configurations not updated")
            }
        }
        // Run configurations of images that are gone (e.g. sysbuild was turned off, or the app was renamed).
        if (allSynced && wanted.isNotEmpty()) withContext(Dispatchers.EDT) { ZephyrRunConfigUpdater.removeStale(project, wanted) }
    }

    /** Writes (or removes, if it can't be generated) the debug profile of one image. */
    private suspend fun generateImageProfile(localJson: Path, build: ZephyrBuild, image: ZephyrImage): GeneratedProfile? {
        val id = OpenOcdProfileBuilder.profileId(build, image)
        val name = OpenOcdProfileBuilder.profileName(build.buildDir, image.name)
        val runnersYaml = image.buildDir.resolve(RunnersYaml.RELATIVE_PATH)
        val profile = try {
            if (!Files.isRegularFile(runnersYaml)) throw ProfileGenerationException("$runnersYaml not found")
            generate(image.buildDir, runnersYaml, id, name)
        } catch (e: ProfileGenerationException) {
            // e.g. the board was switched to one without OpenOCD: don't leave a stale profile around.
            if (writeIfChanged(localJson) { DebugProfilesJson.remove(it, id) }) {
                LOG.info("Removed debug profile $id from $localJson")
            }
            val message = "Zephyr debug profile not generated for ${image.name} (${image.buildDir}): ${e.message}"
            // Only the default image is what Run/Debug use; other sysbuild images (e.g. a bootloader for another
            // core or board) are just logged.
            if (image.isDefault) reportProblem(image.buildDir, message) else LOG.info(message)
            return null
        }
        reportProblem(image.buildDir, null)
        profile.tclPort?.let { tclPorts[profile.id] = it }
        if (writeIfChanged(localJson) { DebugProfilesJson.upsert(it, profile.json) }) {
            LOG.info("Debug profile '${profile.name}' written to $localJson")
            LOG.debug(
                "Debug profile ${profile.id} from $runnersYaml\n" +
                    "  server: ${profile.serverCommandLine.joinToString(" ")}\n" +
                    "  gdb: ${profile.gdb}\n" +
                    "  connection script: ${profile.connectionScript.joinToString(" | ")}\n" +
                    "  elf: ${profile.elfFile}",
            )
        } else {
            LOG.info("Debug profile '${profile.name}' is up to date")
        }
        return profile
    }

    private suspend fun generate(buildDir: Path, runnersYaml: Path, id: String, name: String): GeneratedProfile {
        val runners = RunnersYaml.read(runnersYaml)
        val dotConfigFile = buildDir.resolve("zephyr/.config")
        val dotConfig = if (Files.isRegularFile(dotConfigFile))
            OpenOcdProfileBuilder.parseDotConfig(Files.readString(dotConfigFile)) else emptyMap()
        val python = ZephyrVenvEnvironmentCustomizer.pythonExecutable(buildDir)
        LOG.debug(
            "runners.yaml: runners=${runners.runners}, flash-runner=${runners.flashRunner}, " +
                "debug-runner=${runners.debugRunner}; west venv Python: ${python ?: "not found in CMakeCache.txt"}",
        )
        // Espressif boards (those with the esp32 flash runner) need Espressif's OpenOCD.
        val openocdEsp32 = if ("esp32" in runners.runners) openocdEsp32(python) else null
        return OpenOcdProfileBuilder.build(runners, buildDir, dotConfig, openocdEsp32, id, name) { gdb -> PythonGdb.find(gdb, python) }
    }

    /** `openocd-esp32` from the west venv, installed there first if missing. Null falls back to `runners.yaml`. */
    private suspend fun openocdEsp32(python: Path?): Path? {
        if (python == null || !Files.isRegularFile(python)) {
            LOG.info("West venv Python unknown; using the OpenOCD from runners.yaml")
            return null
        }
        if (OpenOcdEsp32.isInstalled(python)) {
            LOG.info("Using ${OpenOcdEsp32.executable(python)}")
            return OpenOcdEsp32.executable(python)
        }
        LOG.info("${OpenOcdEsp32.PACKAGE} is not installed in the venv of $python; installing it")
        return try {
            val exe = withBackgroundProgress(project, "Installing ${OpenOcdEsp32.PACKAGE} into the west venv") {
                withContext(Dispatchers.IO) { OpenOcdEsp32.install(python) }
            }
            notify("Installed ${OpenOcdEsp32.PACKAGE} (Espressif OpenOCD) into the west venv: $exe", NotificationType.INFORMATION)
            exe
        } catch (e: OpenOcdInstallException) {
            notify(
                "Could not install ${OpenOcdEsp32.PACKAGE} (${e.message}). Debugging ESP32 needs it; install it with " +
                    "<code>${StringUtil.escapeXmlEntities(OpenOcdEsp32.manualInstallCommand(python))}</code> and reload the project.",
                NotificationType.WARNING,
            )
            null
        }
    }

    /** Ids of the debug profiles this plugin generates for the project's build dirs (all sysbuild images). */
    fun profileIds(): Set<String> = buildDirs().flatMapTo(HashSet()) { (dir, _) ->
        val build = runCatching { ZephyrBuild.detect(dir) }.getOrNull()
        build?.images?.map { OpenOcdProfileBuilder.profileId(build, it) } ?: listOf(OpenOcdProfileBuilder.profileId(dir))
    }

    /** OpenOCD Tcl port of a generated profile. */
    fun tclPort(profileId: String): Int? = tclPorts[profileId]

    /** CMake profile generation dirs (for West projects: the west build dir), with the CMake profile name. */
    private fun buildDirs(): List<Pair<Path, String?>> {
        val infos = CMakeWorkspace.getInstance(project).profileInfos
        val dirs = infos.map { it.generationDir.toPath().toAbsolutePath().normalize() to it.profile.name }
        if (dirs.isNotEmpty()) return dirs.distinctBy { it.first }
        val base = project.basePath ?: return emptyList()
        return listOf(Path.of(base, "build") to null)
    }

    private fun debugProfilesFile(): Path? = project.basePath?.let { Path.of(it, ".idea", "debug-profiles.local.json") }

    /** Returns whether the file was written. */
    private fun writeIfChanged(file: Path, change: (String?) -> String?): Boolean {
        val existing = if (Files.isRegularFile(file)) Files.readString(file) else null
        val updated = change(existing) ?: return false
        Files.createDirectories(file.parent)
        Files.writeString(file, updated)
        // CLion watches this file through the VFS and reloads the profiles when it changes.
        LocalFileSystem.getInstance().refreshNioFiles(listOf(file))
        return true
    }

    private fun isProfileLoaded(id: String) =
        CidrDebugProfileManager.getInstance().getDebugProfiles(project).any { it.id == id }

    /**
     * CLion reloads `.idea/debug-profiles.local.json` asynchronously after the VFS refresh (typically within a few
     * milliseconds). That reload does not publish `CidrDebugProfileListener.debugProfilesChanged` (only changes made
     * through CLion's own storage API do), so poll. The timeout is only a safety net.
     */
    private suspend fun awaitProfileLoaded(id: String): Boolean =
        withTimeoutOrNull(10_000) {
            while (!isProfileLoaded(id)) delay(50)
        } != null

    private fun reportProblem(buildDir: Path, message: String?) {
        if (lastProblem[buildDir] == message) return
        lastProblem[buildDir] = message
        if (message == null) return
        LOG.info(message)
        notify(message, NotificationType.WARNING)
    }

    private fun notify(message: String, type: NotificationType) {
        LOG.debug { "Notification ($type): $message" }
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(message, type)
            .notify(project)
    }

    companion object {
        fun getInstance(project: Project): ZephyrDebugService = project.service()
    }
}

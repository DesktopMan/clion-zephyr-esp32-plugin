package zephyrdebug

import com.intellij.cidr.debugger.profiles.CidrDebugProfileManager
import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RunProfile
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.jetbrains.cidr.cpp.execution.CMakeAppRunConfiguration
import com.jetbrains.cidr.cpp.execution.CMakeAppRunConfigurationType
import com.jetbrains.cidr.cpp.execution.CMakeBuildConfigurationHelper
import com.jetbrains.cidr.execution.BuildTargetAndConfigurationData
import com.jetbrains.cidr.execution.BuildTargetData
import com.jetbrains.cidr.execution.CidrBuildBeforeRunTaskProvider
import com.jetbrains.cidr.execution.ExecutableData
import java.nio.file.Path

/**
 * Maintains one CMake Application run configuration per Zephyr image, named "ESP32: <image>"
 * ([OpenOcdProfileBuilder.configurationName]); a plain build has one image, a sysbuild build one per domain:
 * - build target `all`, so the Build button only builds (for sysbuild: all images);
 * - before-launch steps: CLion's regular build, then `west flash` ([WestFlashBeforeRunTaskProvider]), so
 *   Run/Debug build + flash first (for sysbuild: all images, in `flash_order`, whichever configuration is used);
 * - Run stops there ([Esp32RunRunner]);
 * - executable: the image's `zephyr.elf`, debugged with the image's GDB server profile (OpenOCD + GDB).
 *
 * The default image's configuration (the one `west debug` would debug) is selected when it's created.
 * Configurations with the "West flash" step are the plugin's ([isOwned]).
 */
object ZephyrRunConfigUpdater {
    private val LOG = logger<ZephyrRunConfigUpdater>()

    data class ImageRun(val image: ZephyrImage, val profile: GeneratedProfile) {
        val name: String get() = OpenOcdProfileBuilder.configurationName(image.name)
    }

    /** Whether [profile] is one of the plugin's run configurations. */
    fun isOwned(profile: RunProfile): Boolean =
        profile is CMakeAppRunConfiguration && profile.beforeRunTasks.any { it is WestFlashBeforeRunTask }

    /**
     * Must be called on the EDT.
     * @return false if the CMake model isn't available yet (no targets), so the caller can retry later
     */
    fun update(project: Project, images: List<ImageRun>, cmakeProfileName: String?): Boolean {
        val helper = CMakeBuildConfigurationHelper(project)
        if (helper.targets.isEmpty()) {
            return false
        }
        val runManager = RunManager.getInstance(project)
        val selectedBefore = runManager.selectedConfiguration
        val created = ArrayList<Pair<RunnerAndConfigurationSettings, ImageRun>>()
        for (run in images) {
            val settings = update(project, helper, run, cmakeProfileName) ?: continue
            if (settings.second) created += settings.first to run
        }

        // The debug profile selection is keyed by (selected run configuration, active build profile target), so each
        // new configuration is selected and its CMake build profile target activated before selecting its profile;
        // otherwise CLion drops the entry on save. Later regenerations keep the same profile ids, so the selection
        // stays valid (also after board changes).
        for ((settings, run) in created) {
            runManager.selectedConfiguration = settings
            val targetId = cmakeProfileName?.let { "${WestFlashBeforeRunTaskProvider.CMAKE_TARGET_PREFIX}$it" }
            ExecutionTargetManager.getTargetsToChooseFor(project, settings.configuration)
                .firstOrNull { it.id == targetId }
                ?.let { ExecutionTargetManager.setActiveTarget(project, it) }
                ?: LOG.debug("Execution target $targetId not found; debug profile selection may not persist")
            CidrDebugProfileManager.getInstance().setCurrentDebugProfile(project, run.profile.id)
            LOG.info("Created run configuration '${settings.name}' using debug profile '${run.profile.name}'")
        }
        if (created.isNotEmpty()) {
            // Select the default image's configuration when it's new (or nothing was selected); otherwise keep the user's choice.
            val default = created.firstOrNull { it.second.image.isDefault }?.first
            runManager.selectedConfiguration = default
                ?: selectedBefore?.takeIf { runManager.allSettings.contains(it) }
                ?: images.firstOrNull { it.image.isDefault }?.let { runManager.findConfigurationByTypeAndName(type(), it.name) }
        }
        return true
    }

    /** Removes the plugin's "ESP32: …" run configurations whose image is gone. Must be called on the EDT. */
    fun removeStale(project: Project, wanted: Set<String>) {
        val runManager = RunManager.getInstance(project)
        val stale = runManager.getConfigurationSettingsList(type()).filter {
            it.name.startsWith(OpenOcdProfileBuilder.configurationName("")) && it.name !in wanted && isOwned(it.configuration)
        }
        for (settings in stale) {
            LOG.info("Removing run configuration '${settings.name}' (its image is no longer built)")
            runManager.removeConfiguration(settings)
        }
    }

    /** @return the configuration and whether it was created, or null if a same-named configuration isn't ours to change */
    private fun update(
        project: Project,
        helper: CMakeBuildConfigurationHelper,
        run: ImageRun,
        cmakeProfileName: String?,
    ): Pair<RunnerAndConfigurationSettings, Boolean>? {
        val runManager = RunManager.getInstance(project)
        val type = type()
        val name = run.name
        val existing = runManager.findConfigurationByTypeAndName(type, name)
        val settings = existing ?: runManager.createConfiguration(name, type.configurationFactories.first())
        val configuration = settings.configuration as? CMakeAppRunConfiguration ?: run {
            LOG.warn("Run configuration '$name' is not a CMake Application configuration; left alone")
            return null
        }

        // Apply the layout on creation and repair configurations whose build target can't be resolved.
        // Otherwise leave user changes alone.
        val needsLayout = existing == null ||
            (!configuration.isBuildAllTargets && helper.findTarget(configuration.targetAndConfigurationData?.target) == null)
        if (needsLayout) {
            // "All targets" is stored like CLion's own editor does it: explicit build target `all` plus only the
            // CMake profile name (EXPLICIT_BUILD_TARGET_NAME="all" CONFIG_NAME="West").
            configuration.explicitBuildTargetName = CMakeAppRunConfiguration.ALL_TARGET
            configuration.targetAndConfigurationData = BuildTargetAndConfigurationData(null as BuildTargetData?, cmakeProfileName)
            configuration.beforeRunTasks = listOfNotNull(buildTask(project, configuration), WestFlashBeforeRunTask())
            if (existing != null) LOG.info("Updated run configuration '$name': Build builds all targets, Run/Debug build and run west flash first")
        }
        val elf = run.profile.elfFile.toString()
        // CLion stores the path with forward slashes, so compare as paths.
        val elfChanged = configuration.executableData?.path
            ?.let { runCatching { Path.of(it).normalize() != run.profile.elfFile.normalize() }.getOrDefault(true) } ?: true
        if (elfChanged) {
            if (existing != null) LOG.info("Run configuration '$name': executable ${configuration.executableData?.path} -> $elf")
            configuration.executableData = ExecutableData(elf)
        }
        if (existing != null && !needsLayout && !elfChanged) LOG.info("Run configuration '$name' is up to date")

        if (existing != null && (needsLayout || elfChanged)) {
            // Changed in place: tell listeners (toolbar, persistence) like the run configuration editor does, and
            // re-evaluate the active execution target. A configuration whose target couldn't be resolved leaves it
            // at `default_target`, which keeps Run/Debug disabled and Build hidden until something else updates it.
            project.messageBus.syncPublisher(RunManagerListener.TOPIC).runConfigurationChanged(settings)
            ExecutionTargetManager.update(project)
        }
        if (existing == null) runManager.addConfiguration(settings)
        return settings to (existing == null)
    }

    private fun type() = CMakeAppRunConfigurationType.getInstance()

    /** CLion's regular "Build" before-launch step (builds the configuration's target, here `all`). */
    private fun buildTask(project: Project, configuration: CMakeAppRunConfiguration): BeforeRunTask<*>? {
        // Looked up by class: its ID key's type is private.
        val provider = BeforeRunTaskProvider.EP_NAME.getExtensions(project)
            .firstOrNull { it is CidrBuildBeforeRunTaskProvider }
            ?: return null.also { LOG.warn("CLion's build before-launch step is not available; Run/Debug won't build first") }
        return provider.createTask(configuration)?.apply { isEnabled = true }
    }
}

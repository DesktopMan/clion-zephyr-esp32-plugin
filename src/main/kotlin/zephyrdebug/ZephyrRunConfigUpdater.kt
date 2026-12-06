package zephyrdebug

import com.intellij.cidr.debugger.profiles.CidrDebugProfileManager
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.jetbrains.cidr.cpp.execution.CMakeAppRunConfiguration
import com.jetbrains.cidr.cpp.execution.CMakeAppRunConfigurationType
import com.jetbrains.cidr.cpp.execution.CMakeBuildConfigurationHelper
import com.jetbrains.cidr.cpp.execution.CMakeExplicitTargetBeforeRunTask
import com.jetbrains.cidr.execution.BuildTargetAndConfigurationData
import com.jetbrains.cidr.execution.BuildTargetData
import com.jetbrains.cidr.execution.ExecutableData

/**
 * Maintains an "ESP32 plugin" CMake Application run configuration:
 * - build target `all`, so the Build button only builds;
 * - one before-launch step that builds the CMake target `flash` (Zephyr's target that builds and then runs
 *   `west flash` with the board's flash runner), so Run/Debug build + flash first;
 * - Run stops there ([Esp32RunRunner]);
 * - executable `zephyr.elf`, debugged with the generated GDB server profile (OpenOCD + GDB).
 */
object ZephyrRunConfigUpdater {
    const val NAME = "ESP32 plugin"
    private const val FLASH_TARGET = "flash"
    private val LOG = logger<ZephyrRunConfigUpdater>()

    /**
     * Must be called on the EDT.
     * @return false if the CMake model isn't available yet (no `flash` target), so the caller can retry later
     */
    fun update(project: Project, profile: GeneratedProfile, cmakeProfileName: String?): Boolean {
        val helper = CMakeBuildConfigurationHelper(project)
        if (helper.targets.none { it.name == FLASH_TARGET }) {
            return false
        }
        val runManager = RunManager.getInstance(project)
        val type = CMakeAppRunConfigurationType.getInstance()
        val existing = runManager.findConfigurationByTypeAndName(type, NAME)
        val settings = existing ?: runManager.createConfiguration(NAME, type.configurationFactories.first())
        val configuration = settings.configuration as? CMakeAppRunConfiguration ?: run {
            LOG.warn("Run configuration '$NAME' is not a CMake Application configuration; left alone")
            return true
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
            configuration.beforeRunTasks = listOf(
                CMakeExplicitTargetBeforeRunTask().apply {
                    setExplicitTarget(FLASH_TARGET)
                    isEnabled = true
                },
            )
            if (existing != null) LOG.info("Updated run configuration '$NAME': Build builds all targets, Run/Debug flash first")
        }
        val elf = profile.elfFile.toString()
        val elfChanged = configuration.executableData?.path != elf
        if (elfChanged) {
            if (existing != null) LOG.info("Run configuration '$NAME': executable ${configuration.executableData?.path} -> $elf")
            configuration.executableData = ExecutableData(elf)
        }
        if (existing != null && !needsLayout && !elfChanged) LOG.info("Run configuration '$NAME' is up to date")

        if (existing != null && (needsLayout || elfChanged)) {
            // Changed in place: tell listeners (toolbar, persistence) like the run configuration editor does, and
            // re-evaluate the active execution target. A configuration whose target couldn't be resolved leaves it
            // at `default_target`, which keeps Run/Debug disabled and Build hidden until something else updates it.
            project.messageBus.syncPublisher(RunManagerListener.TOPIC).runConfigurationChanged(settings)
            ExecutionTargetManager.update(project)
        }

        if (existing == null) {
            runManager.addConfiguration(settings)
            runManager.selectedConfiguration = settings
            // The debug profile selection is keyed by (run configuration, active build profile target), so the
            // CMake build profile target must be active before selecting; otherwise CLion drops the entry on save.
            val targetId = cmakeProfileName?.let { "CMakeBuildProfile:$it" }
            ExecutionTargetManager.getTargetsToChooseFor(project, configuration)
                .firstOrNull { it.id == targetId }
                ?.let { ExecutionTargetManager.setActiveTarget(project, it) }
                ?: LOG.debug("Execution target $targetId not found; debug profile selection may not persist")
            // Select ours once.
            // Later regenerations keep the same profile id, so the selection stays valid (also after board changes).
            CidrDebugProfileManager.getInstance().setCurrentDebugProfile(project, profile.id)
            LOG.info("Created run configuration '$NAME' using debug profile '${profile.name}'")
        }
        return true
    }
}

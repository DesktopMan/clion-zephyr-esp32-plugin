package zephyrdebug

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.jetbrains.cidr.cpp.cmake.workspace.CMakeWorkspace
import com.jetbrains.cidr.cpp.cmake.workspace.CMakeWorkspaceListener
import com.jetbrains.cidr.project.workspace.CidrWorkspace
import com.jetbrains.cidr.project.workspace.CidrWorkspaceListener

/** Regenerates after every finished CMake/West reload (initial load, board change, manual reload). */
class ZephyrReloadListener(private val project: Project) : CMakeWorkspaceListener {
    override fun reloadingFinished(canceled: Boolean) {
        logger<ZephyrReloadListener>().debug("CMake reloading finished (canceled=$canceled)")
        if (!canceled) ZephyrDebugService.getInstance(project).scheduleRegenerate("CMake reload")
    }
}

/**
 * Covers opening a project whose CMake model is restored from cache: no reload happens then, but the workspace
 * reports `initialized` once its model (and the `flash` target) is available.
 */
class ZephyrWorkspaceListener(private val project: Project) : CidrWorkspaceListener {
    override fun initialized(workspace: CidrWorkspace) {
        if (workspace is CMakeWorkspace) {
            logger<ZephyrWorkspaceListener>().debug("CMake workspace initialized")
            ZephyrDebugService.getInstance(project).scheduleRegenerate("CMake workspace initialized")
        }
    }
}

/** Covers installing/enabling the plugin while the project is already open and initialized. */
class ZephyrStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        Esp32LogForwarder.install()
        val initialized = CMakeWorkspace.getInstance(project).isInitialized
        logger<ZephyrStartupActivity>().debug("Project ${project.name} opened (CMake workspace initialized=$initialized)")
        if (initialized) ZephyrDebugService.getInstance(project).scheduleRegenerate("project startup")
    }
}

package zephyrdebug

import com.intellij.clion.west.settings.WestSettings
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * CLion's West integration builds with sysbuild only if the West profile's build options contain `--sysbuild`
 * (like `west build`). An app meant for sysbuild (with `sysbuild.cmake` or `sysbuild.conf`) is then built as a
 * plain app, without its other images (bootloader, other cores). This offers to add `--sysbuild` to the profile;
 * CLion then moves the CMake profile to the sysbuild layout and reloads.
 */
object SysbuildHint {
    private val LOG = logger<SysbuildHint>()
    private val SYSBUILD_FILES = listOf("sysbuild.cmake", "sysbuild.conf")
    private const val SYSBUILD = "--sysbuild"
    private const val NO_SYSBUILD = "--no-sysbuild"
    private const val DONT_ASK_KEY = "zephyrdebug.sysbuildHint.dontAsk"

    /** App dirs already offered in this IDE session, per project. */
    private val offered = ConcurrentHashMap.newKeySet<String>()

    fun wantsSysbuild(appDir: Path): Boolean = SYSBUILD_FILES.any { Files.isRegularFile(appDir.resolve(it)) }

    /** `--sysbuild` or `--no-sysbuild` given (the last one wins, as in west's argument parsing). */
    fun explicitSysbuild(buildOptions: String): Boolean? =
        buildOptions.split(Regex("\\s+")).lastOrNull { it == SYSBUILD || it == NO_SYSBUILD }?.let { it == SYSBUILD }

    fun withSysbuild(buildOptions: String): String =
        (buildOptions.split(Regex("\\s+")).filter { it.isNotEmpty() && it != NO_SYSBUILD } + SYSBUILD).joinToString(" ")

    /** Called for a plain (non-sysbuild) build of the West profile [westProfileName]. */
    fun check(project: Project, build: ZephyrBuild, westProfileName: String?) {
        if (build.isSysbuild || westProfileName == null) return
        val cache = build.buildDir.resolve("CMakeCache.txt")
        if (!Files.isRegularFile(cache)) return
        val appDir = ZephyrVenvEnvironmentCustomizer.parseCMakeCache(Files.readAllLines(cache))["APPLICATION_SOURCE_DIR"]
            ?.let { Path.of(it) } ?: return
        if (!wantsSysbuild(appDir)) return
        val options = WestSettings.getInstance(project).westProfileFor(westProfileName)?.buildOptions.orEmpty()
        if (explicitSysbuild(options) != null) return // --no-sysbuild: built plain on purpose
        val properties = PropertiesComponent.getInstance(project)
        val key = "$DONT_ASK_KEY:$appDir"
        if (properties.getBoolean(key) || !offered.add("${project.locationHash}:$appDir")) return

        LOG.info("${appDir.fileName} has sysbuild files but West profile '$westProfileName' builds it without sysbuild")
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(
                "${appDir.fileName} uses sysbuild",
                "CLion builds it without sysbuild, so its other images (e.g. MCUboot, other cores) are not built or " +
                    "flashed. Enabling it adds <code>$SYSBUILD</code> to the build options of West profile '$westProfileName'.",
                NotificationType.INFORMATION,
            )
            .addAction(NotificationAction.createSimpleExpiring("Enable sysbuild") {
                LOG.info("Adding $SYSBUILD to the build options of West profile '$westProfileName'")
                WestSettings.getInstance(project).updateWestProfile(westProfileName) {
                    it.copy(buildOptions = withSysbuild(it.buildOptions.orEmpty()))
                }
            })
            .addAction(NotificationAction.createSimpleExpiring("Don't ask again") { properties.setValue(key, true) })
            .notify(project)
    }
}

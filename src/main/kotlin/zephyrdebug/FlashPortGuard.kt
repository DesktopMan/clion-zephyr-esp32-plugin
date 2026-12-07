package zephyrdebug

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project

/**
 * Frees serial ports for `west flash`: esptool needs exclusive access to the board's port, and (unless a port is
 * configured) it tries every port, so anything in the IDE holding a port open is released first.
 *
 * Implemented for optional plugins (see `zephyr-serial-monitor.xml`), so the core has no dependency on them.
 */
interface FlashPortGuard {
    /** Called before flashing, from a background thread. */
    fun release(project: Project): Released

    fun interface Released {
        /** After a successful flash, from a background thread: reopen what [release] closed. */
        fun restore()
    }

    companion object {
        val EP_NAME = ExtensionPointName<FlashPortGuard>("zephyrdebug.flashPortGuard")

        /** A guard that fails is skipped: the flash may still work. */
        fun releaseAll(project: Project): List<Released> = EP_NAME.extensionList.mapNotNull {
            try {
                it.release(project)
            } catch (e: Exception) {
                logger<FlashPortGuard>().warn("Could not free serial ports for flashing (${it.javaClass.simpleName})", e)
                null
            }
        }
    }
}

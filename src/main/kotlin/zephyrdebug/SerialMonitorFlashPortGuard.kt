package zephyrdebug

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.plugins.serialmonitor.service.PortStatus
import com.intellij.plugins.serialmonitor.service.SerialPortService
import com.intellij.plugins.serialmonitor.ui.SerialMonitor
import com.intellij.ui.content.Content

private val LOG = logger<SerialMonitorFlashPortGuard>()

/**
 * Disconnects the connected tabs of CLion's Serial Monitor (Serial Port Monitor plugin) before flashing, and
 * reconnects them and shows the Serial Monitor afterwards. Registered only if that plugin is installed.
 *
 * All connected tabs are closed: esptool picks the port itself by trying each one.
 */
class SerialMonitorFlashPortGuard : FlashPortGuard {
    override fun release(project: Project): FlashPortGuard.Released {
        val ports = service<SerialPortService>()
        val closed = onEdt {
            tabs(project).filter { (_, monitor) -> ports.portStatus(monitor.portProfile.portName) == PortStatus.CONNECTED }
                .onEach { (_, monitor) -> monitor.disconnect() }
        }
        if (closed.isEmpty()) return FlashPortGuard.Released {}
        LOG.info("Disconnected Serial Monitor (${closed.joinToString { it.second.portProfile.portName }}) for flashing")
        return FlashPortGuard.Released { restore(project, closed) }
    }

    private fun restore(project: Project, tabs: List<Pair<Content, SerialMonitor>>) {
        // In case the board's reset makes its USB port disappear for a moment (not seen with ESP32-S3 USB Serial/JTAG).
        val ports = service<SerialPortService>()
        for ((_, monitor) in tabs) {
            val port = monitor.portProfile.portName
            val deadline = System.currentTimeMillis() + PORT_TIMEOUT_MS
            while (ports.portStatus(port) !in AVAILABLE && System.currentTimeMillis() < deadline) {
                Thread.sleep(POLL_MS)
            }
        }
        onEdt {
            if (project.isDisposed) return@onEdt
            for ((_, monitor) in tabs) {
                try {
                    monitor.connect()
                } catch (e: Exception) {
                    LOG.warn("Could not reconnect Serial Monitor to ${monitor.portProfile.portName}: ${e.message}")
                }
            }
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW) ?: return@onEdt
            val first = tabs.first().first
            if (first.manager?.isDisposed == false) toolWindow.contentManager.setSelectedContent(first)
            toolWindow.activate(null)
        }
        LOG.info("Reconnected Serial Monitor (${tabs.joinToString { it.second.portProfile.portName }})")
    }

    private fun tabs(project: Project): List<Pair<Content, SerialMonitor>> {
        if (project.isDisposed) return emptyList()
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW) ?: return emptyList()
        return toolWindow.contentManager.contents.mapNotNull { content -> content.getUserData(serialMonitorKey)?.let { content to it } }
    }

    private fun <T> onEdt(action: () -> T): T {
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait({ result = runCatching(action) }, ModalityState.any())
        return result!!.getOrThrow()
    }

    private companion object {
        /**
         * The key of each tab's [SerialMonitor] (`ConnectPanel.kt`'s `SERIAL_MONITOR`): Kotlin-internal, so not
         * accessible from Kotlin source, but a public static getter in bytecode.
         */
        @Suppress("UNCHECKED_CAST")
        val serialMonitorKey: Key<SerialMonitor> by lazy {
            Class.forName("com.intellij.plugins.serialmonitor.ui.ConnectPanelKt", true, SerialMonitor::class.java.classLoader)
                .getMethod("getSERIAL_MONITOR").invoke(null) as Key<SerialMonitor>
        }

        const val TOOL_WINDOW = "Serial Monitor"
        val AVAILABLE = setOf(PortStatus.READY, PortStatus.DISCONNECTED)
        const val PORT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 100L
    }
}

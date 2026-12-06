package zephyrdebug

import com.intellij.clion.embedded.debugtargets.GdbServerService
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerManagerListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

private val LOG = logger<ZephyrDebugServerStopper>()

/**
 * Stops OpenOCD when the debug session ends (normally, or because GDB crashed).
 *
 * CLion runs the server of a "GDB Server" profile as a debug-target service ([GdbServerService], keyed by the
 * debug profile id) and deliberately keeps it running after the session, to reuse it for the next one. It's only
 * stopped when the profiles change, from the Services view, or on IDE exit. A leftover OpenOCD keeps the JTAG
 * adapter busy, so ours is stopped as soon as no debug session is left.
 */
class ZephyrDebugServerStopper(private val project: Project) : XDebuggerManagerListener {
    override fun processStopped(debugProcess: XDebugProcess) {
        val stillDebugging = XDebuggerManager.getInstance(project).debugSessions
            .any { !it.isStopped && it.debugProcess !== debugProcess }
        LOG.debug { "Debug process stopped (other sessions still running: $stillDebugging)" }
        if (!stillDebugging) project.service<DebugServerStopService>().stopAll()
    }
}

@Service(Service.Level.PROJECT)
class DebugServerStopService(private val project: Project, private val scope: CoroutineScope) {
    fun stopAll() {
        val servers = project.getService(GdbServerService::class.java) ?: run {
            LOG.info("GdbServerService not available; can't stop debug servers")
            return
        }
        val running = ZephyrDebugService.getInstance(project).profileIds().filter { isAlive(servers, it) }
        if (running.isEmpty()) {
            LOG.debug("No debug server of ours running")
            return
        }
        scope.launch(Dispatchers.IO) {
            for (id in running) {
                LOG.info("Debug session ended, stopping debug server of profile $id")
                // OpenOCD's `shutdown` exits with 0, so CLion doesn't report a failed debug server.
                if (!shutdownViaTcl(id)) servers.stop(id)
            }
            if (awaitExit(servers, running)) {
                LOG.info("Debug server(s) stopped")
                return@launch
            }
            for (id in running.filter { isAlive(servers, it) }) {
                // stop() sends SIGINT, which openocd-esp32 catches without exiting; stop() while terminating kills it.
                LOG.info("Debug server of profile $id didn't exit, killing it")
                servers.stop(id)
                if (!awaitExit(servers, listOf(id))) {
                    LOG.warn("Debug server of profile $id still running; killing it again")
                    servers.stop(id)
                }
            }
        }
    }

    private suspend fun awaitExit(servers: GdbServerService, ids: List<String>): Boolean {
        repeat(30) {
            if (ids.none { isAlive(servers, it) }) return true
            delay(100)
        }
        return false
    }

    /** Sends `shutdown` over OpenOCD's Tcl RPC port (commands are terminated by 0x1a). */
    private fun shutdownViaTcl(id: String): Boolean {
        val port = ZephyrDebugService.getInstance(project).tclPort(id) ?: run {
            LOG.debug("No OpenOCD Tcl port known for profile $id; stopping it through CLion")
            return false
        }
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1000)
                socket.getOutputStream().apply { write("shutdown\u001a".toByteArray()); flush() }
            }
            LOG.debug("Sent shutdown to OpenOCD on Tcl port $port")
            true
        } catch (e: IOException) {
            LOG.info("Could not send shutdown to OpenOCD on Tcl port $port: $e")
            false
        }
    }

    private fun isAlive(servers: GdbServerService, id: String) =
        servers.getGdbServerStatus(id).let {
            it == GdbServerService.GdbServerStatus.STARTING || it == GdbServerService.GdbServerStatus.RUNNING
        }
}

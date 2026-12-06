package zephyrdebug

import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/** The plugin's tool window and notification group (ids are also shown as their names); see plugin.xml. */
// No "&": IntelliJ reads it as a mnemonic marker in action texts (View | Tool Windows) but not in the tool window
// header, so it can't be shown correctly in both.
const val TOOL_WINDOW_ID = "ESP32 Run and Debug"
const val NOTIFICATION_GROUP_ID = TOOL_WINDOW_ID

/**
 * Shows the plugin's log (INFO and above) in the "ESP32 Run and Debug" tool window ([TOOL_WINDOW_ID]), in addition
 * to idea.log.
 *
 * The platform logs through java.util.logging with category `#zephyrdebug.<Class>`, so a handler on the
 * `#zephyrdebug` logger receives everything the plugin logs, without changing the log calls.
 */
object Esp32LogForwarder {
    /** Strong reference: JUL only keeps weak references to loggers, which would drop the handler. */
    private val logger: Logger = Logger.getLogger("#zephyrdebug")
    private val time = DateTimeFormatter.ofPattern("HH:mm:ss")

    private val handler = object : Handler() {
        override fun publish(record: LogRecord) {
            if (record.level.intValue() < Level.INFO.intValue()) return
            val thrown = record.thrown?.let { ": $it" } ?: ""
            val line = "${LocalTime.now().format(time)}  ${record.message}$thrown\n"
            val error = record.level.intValue() >= Level.WARNING.intValue()
            // Log calls mostly have no project at hand; the plugin's work is per project, and usually one is open.
            for (project in ProjectManager.getInstance().openProjects) {
                if (!project.isDisposed) project.service<Esp32Console>().print(line, error)
            }
        }

        override fun flush() {}
        override fun close() {}
    }.apply { level = Level.INFO }

    @Volatile
    private var installed = false

    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        logger.addHandler(handler)
    }

    /** On plugin unload, so the handler (and its classes) don't outlive the plugin. */
    @Synchronized
    fun uninstall() {
        if (!installed) return
        installed = false
        logger.removeHandler(handler)
    }
}

/** Console lines of a project; kept (bounded) until the tool window is opened for the first time. */
@Service(Service.Level.PROJECT)
class Esp32Console(private val project: Project) : Disposable {
    private val pending = ArrayDeque<Pair<String, Boolean>>()
    private var console: ConsoleView? = null

    @Synchronized
    fun print(line: String, error: Boolean) {
        val view = console
        if (view != null) {
            view.print(line, if (error) ConsoleViewContentType.ERROR_OUTPUT else ConsoleViewContentType.NORMAL_OUTPUT)
        } else {
            pending.addLast(line to error)
            while (pending.size > MAX_PENDING) pending.removeFirst()
        }
    }

    @Synchronized
    fun createConsole(parent: Disposable): ConsoleView {
        val view = TextConsoleBuilderFactory.getInstance().createBuilder(project).apply { setViewer(true) }.console
        Disposer.register(parent, view)
        Disposer.register(view) { synchronized(this) { if (console === view) console = null } }
        console = view
        for ((line, error) in pending) print(line, error)
        pending.clear()
        return view
    }

    override fun dispose() {}

    companion object {
        private const val MAX_PENDING = 1000
    }
}

/** Removes the log handler when the plugin is unloaded (dynamic plugin update/disable). */
class Esp32PluginUnloadListener : DynamicPluginListener {
    override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        if (pluginDescriptor.pluginId.idString == PLUGIN_ID) Esp32LogForwarder.uninstall()
    }

    private companion object {
        const val PLUGIN_ID = "no.auby.zephyr-esp32"
    }
}

class Esp32ConsoleToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val console = project.service<Esp32Console>().createConsole(toolWindow.disposable)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(console.component, "", false))
    }
}

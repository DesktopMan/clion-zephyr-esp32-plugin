package zephyrdebug

import com.intellij.execution.ExecutionManager
import com.intellij.execution.RunProfileStarter
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.jetbrains.cidr.cpp.execution.CMakeAppRunConfiguration
import org.jetbrains.concurrency.Promise
import org.jetbrains.concurrency.resolvedPromise

/**
 * Run (not Debug) of the plugin's run configuration: only its before-launch step, i.e. build + flash
 * (CMake target `flash`, `west flash`), then done.
 *
 * Without this, CLion's runner for a configuration with a "GDB Server" debug profile also starts OpenOCD and GDB
 * to `load` the program over JTAG and start it, which repeats the flashing.
 * Registered `order="first"` so it is picked before CLion's runner.
 */
class Esp32RunRunner : ProgramRunner<RunnerSettings> {
    override fun getRunnerId() = "Esp32FlashOnlyRunner"

    override fun canRun(executorId: String, profile: RunProfile) =
        executorId == DefaultRunExecutor.EXECUTOR_ID &&
            profile is CMakeAppRunConfiguration &&
            profile.name == ZephyrRunConfigUpdater.NAME

    override fun execute(environment: ExecutionEnvironment) {
        // startRunProfile runs the before-launch tasks first; there's nothing to start afterwards.
        ExecutionManager.getInstance(environment.project).startRunProfile(
            object : RunProfileStarter() {
                override fun executeAsync(environment: ExecutionEnvironment): Promise<RunContentDescriptor?> =
                    resolvedPromise(null)
            },
            environment,
        )
    }
}

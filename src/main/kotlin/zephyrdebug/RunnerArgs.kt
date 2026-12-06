package zephyrdebug

/**
 * Minimal argparse-like view of a west runner argument list.
 *
 * West passes `runners.yaml` args followed by command-line args to the runner's argparse parser,
 * so the last occurrence of a single-valued option wins, and `append` options accumulate.
 * Both `--opt value` and `--opt=value` forms are accepted, as in `runners.yaml`.
 */
class RunnerArgs private constructor(
    private val values: Map<String, List<String>>,
    private val switches: List<String>,
) {
    /** Last value of a single-valued option. */
    fun last(option: String): String? = values[option]?.lastOrNull()

    /** All values of an `append` option, in order. */
    fun all(option: String): List<String> = values[option].orEmpty()

    /** `store_true` flag such as `--no-halt`. */
    fun has(flag: String): Boolean = flag in switches

    /**
     * `argparse.BooleanOptionalAction` such as `--load`/`--no-load`: the last occurrence wins.
     * @param option the positive form, e.g. `--load`
     */
    fun bool(option: String, default: Boolean): Boolean {
        val negative = "--no-" + option.removePrefix("--")
        for (s in switches.asReversed()) {
            if (s == option) return true
            if (s == negative) return false
        }
        return default
    }

    companion object {
        /** Options that take no value (openocd runner, common runner and `west debugserver` options). */
        private val FLAGS = setOf(
            "--verify", "--verify-only", "--tui", "--no-halt", "--no-init", "--no-targets", "--rtt-server",
            "--use-hex", "--use-elf", "--use-bin", "--dry-run", "--skip-rebuild", "--context",
            "--erase", "--no-erase", "--reset", "--no-reset", "--load", "--no-load", "--batch", "--no-batch",
        )

        private val SHORT = mapOf(
            "-r" to "--runner", "-d" to "--build-dir", "-i" to "--dev-id", "-f" to "--file",
            "-t" to "--file-type", "-O" to "--tool-opt", "-H" to "--context",
        )

        fun parse(tokens: List<String>): RunnerArgs {
            val values = LinkedHashMap<String, MutableList<String>>()
            val switches = ArrayList<String>()
            var i = 0
            while (i < tokens.size) {
                val token = tokens[i++]
                if (token == "--" || !token.startsWith("-")) continue
                val eq = token.indexOf('=')
                if (token.startsWith("--") && eq > 0) {
                    values.getOrPut(token.substring(0, eq)) { mutableListOf() }.add(token.substring(eq + 1))
                    continue
                }
                val name = SHORT[token] ?: token
                if (name in FLAGS) {
                    switches.add(name)
                } else if (i < tokens.size) {
                    values.getOrPut(name) { mutableListOf() }.add(tokens[i++])
                }
            }
            return RunnerArgs(values, switches)
        }
    }
}

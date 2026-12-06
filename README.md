# Zephyr ESP32 Run & Debug (CLion plugin)

Lets you build, flash and debug Zephyr projects on **ESP32 hardware** in CLion with the regular Run/Debug
buttons, without writing debug configurations by hand.

The plugin targets ESP32 only (Zephyr's esp32 flash runner, OpenOCD for debugging). Other boards and
platforms are not supported and not planned.

After a West project is loaded or reloaded (for example after changing the board), the plugin reads
`build/zephyr/runners.yaml` and sets up CLion to do what `west flash`, `west debugserver` and `west debug` do.

## What it does

- **Generates a "GDB Server" debug profile named "ESP32 plugin"** that starts OpenOCD and connects GDB the same way Zephyr's openocd
  runner does, including the runner's `--gdb-init` commands.
- **Installs Espressif's OpenOCD** (`openocd-esp32` from PyPI) into the west venv if it is missing, and uses it
  instead of the Zephyr SDK's OpenOCD, which lacks the ESP32 support the board configs need. It installs with the
  venv's pip, or with `uv` for venvs created by `uv venv` (which have no pip).
- **Creates an "ESP32 plugin" run configuration.** *Run* builds and flashes (via the `flash` target, i.e.
  `west flash`) and is done; *Debug* builds, flashes and then debugs `zephyr.elf`.
- **Puts the west venv on `PATH`** for CMake, builds and GDB, so tools like `esptool` are found.
- **Uses the Python-enabled `*-gdb-py`** from the Zephyr SDK when the venv's Python can support it, avoiding
  CLion's "Error during python setup".
- **Stops OpenOCD when the debug session ends**, so the JTAG adapter isn't left busy.

## Installing

1. In CLion: *Settings → Plugins → ⚙ → Manage Plugin Repositories…*, add:

   ```
   https://desktopman.github.io/clion-zephyr-esp32-plugin/updatePlugins.xml
   ```

2. Search for **Zephyr ESP32 run & debug** in the *Marketplace* tab and install it.

CLion then offers new versions like any other plugin update.

## Development

See [DEVELOPMENT.md](DEVELOPMENT.md) for building from source and releasing.

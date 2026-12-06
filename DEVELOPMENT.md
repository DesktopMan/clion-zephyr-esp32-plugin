# Development

## Building

Set `clionPath` in `gradle.properties` to a local CLion installation, then:

```sh
./gradlew buildPlugin   # plugin zip in build/distributions/
./gradlew runIde        # try it in a sandboxed CLion
./gradlew test
```

Install the zip via *Settings → Plugins → ⚙ → Install Plugin from Disk…*

## Releasing

Push a tag with a higher version, e.g. `git tag v0.2.0 && git push origin v0.2.0`. The `Release` workflow builds
the plugin, attaches the zip to a GitHub release and updates `updatePlugins.xml` on GitHub Pages.

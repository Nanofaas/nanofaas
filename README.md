# NanoFaaS platform candidate

This repository assembles components from the revisions in [bom.yaml](bom.yaml).
The Gradle plugin resolves each selection and verifies its output. Component
builds still live in the server and catalog repositories.

This is an unpublished development candidate. The target Git URLs in the BOM
are reserved for the migration. See [migration notes](docs/migration.md) for
the local setup and release gates.

On Linux with JDK 25, Rust 1.100.1, Python 3.12+, uv, Git and Docker, set
`PLUGIN` to an absolute path to the candidate plugin checkout. Configure the
four temporary Git mirrors as described in the migration notes.

```sh
./gradlew -PnanofaasPluginDir="$PLUGIN" check
for name in core-java core-rust local-demo local-demo-rust
do
  ./gradlew -PnanofaasPluginDir="$PLUGIN" assembleRecipe -Precipe="recipes/$name.yaml" || exit 1
done
uv run --no-project --with pytest --with pyyaml pytest -q tests/assembly.py
```

The two core recipes build the server and its CLI without optional modules.
The legacy demo recipes build a server with the asynchronous queue and local
container provider plus Java Lite and Python implementations of word-stats.
Use a dedicated Docker environment with the demo tags available. Assembly
writes `build/recipes/<name>/distribution.json` and does not publish images.

The checks in `tests/assembly.py` require a clean platform checkout and the
four reports from the same commit, with the local images still available.
They verify artifact bytes, component identities and image IDs. API and
behavioral compatibility require separate checks.

# ows-migrate

Open Workflow **0.8 → 1.0** converter.

---

## Install (no Java required)

Download a pre-built binary from the [releases page](../../releases) and place it on your PATH, or use the one-liner for your platform.

**macOS / Linux**
```bash
curl -fsSL https://raw.githubusercontent.com/open-workflow-specification/migration-tool/main/install.sh | bash
```

**Windows (PowerShell)**
```powershell
irm https://raw.githubusercontent.com/open-workflow-specification/migration-tool/main/install.ps1 | iex
```

---

## Usage

```
ows-migrate <input-file> [-o <output-file>] [-f yaml|json] [-n <namespace>]
```

| Flag | Description | Default |
|------|-------------|---------|
| `-o`, `--output` | Output file path (format inferred from extension) | `<input-stem>-migrated.yaml` |
| `-f`, `--format` | Output format: `yaml` or `json` | `yaml` |
| `-n`, `--namespace` | Namespace written to the 1.0 document header | `default` |
| `-r`, `--report`| Report file path (format inferred from extension) | `<input-stem>-report.json` |
| `--report-format`| Report file format: `json` or `md`/`markdown` | `json` |
| `--strict`| Treat migration warnings as failures | `false` |

- Input can be `.json`, `.yaml`, or `.yml`
- In cases where the format inferred from the extesion for `-o` or `-r` conflicts with the format of `-f` or `--report-format` an error will be thrown.

**Examples**

```bash
# Default output → samples/hello-migrated.yaml
ows-migrate samples/hello.json

# Explicit output path
ows-migrate samples/hello.json -o results/hello-v1.yaml

# Output as JSON
ows-migrate samples/hello.json -f json

# Custom output path and namespace
ows-migrate samples/hello.json -o results/hello-v1.yaml -n my-org

# Custon report output
ows-migrate samples/hello.json -r reports/hello-report.json

# Report output as md
ows-migrate samples/hello.json --report-format md

# Strict Migration
ows-migrate samples/hello.json --strict true
```

---

## Build from source

Requires Java 17+ and Maven 3.8+.

### Prerequisites: 0.8 SDK Installation
Because the 0.8 SDK shares package names with the 1.0 SDK, it is referenced under a local coordinate (`io.serverlessworkflow.v08:serverlessworkflow-api:4.1.0.Final`). Before building with Maven directly, install it into your local repository:

```bash
mvn dependency:get -q -Dartifact=io.serverlessworkflow:serverlessworkflow-api:4.1.0.Final
mvn install:install-file -q \
  -Dfile="${HOME}/.m2/repository/io/serverlessworkflow/serverlessworkflow-api/4.1.0.Final/serverlessworkflow-api-4.1.0.Final.jar" \
  -DgroupId=io.serverlessworkflow.v08 \
  -DartifactId=serverlessworkflow-api \
  -Dversion=4.1.0.Final \
  -Dpackaging=jar
```

Alternatively, you can run `./build.sh` which executes this setup automatically.

### Build Artifacts

**Fat jar (requires Java to run)**
```bash
mvn package
java -jar target/spec-convert.jar <input-file> [-o <output-file>] [-f yaml|json] [-n <namespace>]
```

**Native binary (no Java required to run)**

Requires [GraalVM JDK 21](https://www.graalvm.org/downloads/) to build.

```bash
mvn package -Pnative
./target/ows-migrate <input-file> [-o <output-file>] [-f yaml|json] [-n <namespace>]
```

### Tests

```bash
mvn test
```

The tests migrate the examples from the [0.8.x examples README](https://github.com/open-workflow-specification/specification/blob/0.8.x/examples/README.md) and check them against the [`main` branch examples](https://github.com/open-workflow-specification/specification/tree/main/examples). The example files are committed under `src/test/resources/examples/`, so running the tests needs no network access and no extra tooling.

#### Running on the 1.0 / SDK 8 platform

A second, separate suite in [`sdk8-tests/`](sdk8-tests/) checks that migrated workflows actually load and run on the new platform ([SDK 8](https://github.com/open-workflow-specification/sdk-java), `cloud.openworkflow.sdk`). For each 0.8 example it runs the **built CLI jar**, loads the result with SDK 8 (including its JSON-schema validation), builds a workflow definition, and starts an instance.

```bash
mvn package                          # builds target/spec-convert.jar
mvn -f sdk8-tests/pom.xml test       # requires a Java 21+ JDK
```

It is a separate Maven project because SDK 8 (Java 21, Jackson 3) cannot share a classpath with the SDK 7 / Jackson 2 libraries the tool itself is built on. If the jar has not been built, the suite skips rather than fails. Workflows that call external services are verified up to "builds a definition" and are not executed, so the suite never makes network calls. SDK 8 requires the target of a `run: workflow` task to be registered, so the suite registers an empty stub for each child workflow; the parent's `run` task is genuinely executed, the child's behaviour is not under test.

Three scenario classes go further and check the *data* a migrated workflow ends with, using only `set` tasks in place of calls and no network: `DataFlowScenarioTest` (action results merged into the state data), `ForEachScenarioTest` (loop variable and action conditions) and `EventScenarioTest` (event and callback states waiting for a CloudEvent that the test publishes in-process through the SDK's in-memory event bus).

`scripts/fetch-examples.py` is a **contributor-only** helper for refreshing those example files from GitHub (requires Python 3 and PyYAML). It is not part of the build, is not shipped in the release binaries, and is not needed to build, test or run the tool.

---


## Conversion details

See [`CONVERSION_NOTES.md`](CONVERSION_NOTES.md) for a full description of the field mappings and state-type handling.

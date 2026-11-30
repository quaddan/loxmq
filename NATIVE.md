<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# Building the native program

`loxmq` can be built as a **native program**: one file that starts without
Java installed. This is what runs in production.

| | Java version | Native program |
|---|---|---|
| Start-up | about 2 seconds | less than a second |
| Memory at rest | about 250 MB | about 50–80 MB |
| What you ship | a folder of jar files | one file of about 94 MB |
| Build time | a few seconds | 3 to 10 minutes |

Both behave the same. If you only want to try loxmq, the Java version or the
Docker image is enough.

---

## Build it

You only need Docker — the build runs inside a container, so nothing else has
to be installed.

```bash
./mvnw package -Pnative -Dquarkus.profile=dev \
       -Dquarkus.native.container-build=true -DskipTests
```

The result is `target/loxmq-<version>-runner`.

- The first build downloads the builder image and takes about 10 minutes.
  Later builds take about 3 minutes.
- `-Dquarkus.profile=dev` is for a build on your own machine: the `staging`
  and `prod` profiles expect TLS certificates in `/opt/loxmq/certs`.

## Run it

```bash
./target/loxmq-<version>-runner

# Start without connecting to anything (useful for a quick check):
./target/loxmq-<version>-runner -Dloxone.boot.auto-start=false
```

Installing it as a service is described in [INSTALL.md](./INSTALL.md).

## Test it

The quick tests (`./mvnw test`) run on Java and cannot see a problem that only
exists in the native program. To test the native program itself:

```bash
./mvnw verify -Pnative,integration
```

This builds the native program, then runs the integration tests against it.
Add `-Dquarkus.native.reuse-existing=true` to reuse the program you just built
instead of building it again.

---

## The one rule to remember

In a native program, an object can only be converted to or from JSON if the
build knows about its class in advance.

- Objects returned by a REST endpoint are registered automatically.
- Objects you convert **by hand** (`ObjectMapper.writeValue…`, `readValue`,
  `treeToValue`) must be added to the list in
  `src/main/java/com/quaddan/iot/loxmq/util/NativeReflectionConfig.java`.

If you forget, nothing fails on Java: the tests pass. In the native program
the JSON simply comes out **empty** (`{}`), with no error. That is why a
change of this kind needs a test against the native program.

## When to rebuild the native program

| Your change | Rebuild and test native? |
|---|---|
| Documentation, comments, page texts, styles | No |
| Ordinary Java code covered by the quick tests | Usually not |
| A new object converted to or from JSON by hand | **Yes** |
| A new page, a new file read from inside the program | **Yes** |
| A new library, or a library upgrade | **Yes** |

When in doubt, rebuild.

---

## Common problems

| Symptom | Cause and fix |
|---|---|
| A JSON answer is `{}` or empty in the native program only | The class is not registered — add it to `NativeReflectionConfig`. |
| The build fails on a web page with *"Only type-safe expressions are allowed"* | A `{word}` in the page, even inside a script or a comment, is read as a template expression. Write `{ word}` with a space, or reword. |
| The native build fails while the Java build works | Build with `-Dquarkus.native.container-build=true`, so the container provides the matching tools instead of your machine. |
| A file shipped with the program is "not found" at run time | It must be declared in `quarkus.native.resources.includes` in `application.yaml`. |
| The native build runs twice in a row | In `pom.xml`, the Quarkus build plugin must not have an `<executions>` block: the project packaging already triggers the build once. |

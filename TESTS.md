<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# Running the tests

There are three levels of tests. Each level takes longer and checks more.

| Level | Command | Needs | Takes | Checks |
|---|---|---|---|---|
| **Quick tests** | `./mvnw test` | nothing | a couple of minutes | the logic, with a simulated Miniserver and a simulated broker |
| **Integration tests** | `./mvnw verify -Pintegration` | Docker | a few minutes | the packaged program against a real MQTT broker started in Docker |
| **Native tests** | `./mvnw verify -Pnative,integration` | Docker | about 10 minutes | the same, against the native program |

The tests bring their own simulated Miniserver and their own broker; they are
not meant to touch your real installation.

---

## Your own `.env` file

A `.env` file in the project folder is loaded automatically by the
application — during the tests too. The quick tests are protected against it:
the values they check (app id, broker credentials) are fixed by the build, so
you can keep your `.env` where it is.

If a test still behaves differently on your machine than on GitHub (which has
no `.env`), run it once without the file to find out:

```bash
mv .env .env.disabled && ./mvnw test ; mv .env.disabled .env
```

## Useful commands

```bash
./mvnw test                                    # all quick tests
./mvnw test -Dtest=AppInfoPublisherTest        # one test class
./mvnw test -Dtest='AppInfoPublisherTest#firesAppInfoOnConnected'   # one test
./mvnw test -o                                 # without checking the network for updates

./mvnw verify -Pintegration                    # quick + integration tests
./mvnw verify -Pintegration -Dit.test=LiveStatesPageIT   # one integration test
```

For the native tests, see [NATIVE.md](./NATIVE.md).

## Where the tests are

All tests are in `src/test/java/`, next to the code they check.

- Files ending in **`Test.java`** are quick tests.
- Files ending in **`IT.java`** are integration tests.

The integration tests start two helpers by themselves: a small fake Miniserver
that answers like a real one, and an MQTT broker in a Docker container.

An integration test also fails when the program wrote an unexpected error to
its `error.log` while the test ran — even if everything the test asked for
came back right. The message shows the line. If the line is legitimate (the
program reports a lost connection at error level on purpose), add it to the
list in `ProgramErrorLogGuard`.

No test asks a server on the internet: the automatic firmware check is
switched off in the tests.

A few quick tests do not run the program at all: they read the sources and
fail when a rule of the project is forgotten — how a thread is created, how
the reason of a failure is written, the translations, the scripts of the web
pages (`ProgramThreadsTest`, `ExceptionMessagesTest`, `TranslationsTest`,
`PageScriptsTest`, `WebPagesLoadNothingExternalTest`). Their message says what
to change.

The addresses of the REST API and of the pages are listed in one test
(`ApplicationSmokeTest.everyAddressIsStillServed`). It fails when an address
disappears, is renamed, or appears: add a new address to its list — and
remember that removing or renaming one breaks whoever calls it.

## What to test when you change something

| You changed… | Run |
|---|---|
| Java code | the quick tests |
| Anything that connects to the Miniserver or the broker | the integration tests too |
| A JSON conversion written by hand, a new page, a library | the native tests too |

A new behaviour needs a new test. A bug fix needs a test that fails without
the fix.

## If a test fails only sometimes

- Tests that fail on your machine but pass on GitHub: try without your `.env`
  file (see above).
- `Could not load class …` or `NoClassDefFoundError` right after you changed a
  file: an IDE open on the project (IntelliJ, VS Code) was rebuilding the same
  `target/` folder while the tests started. Run them again.
- An integration test that cannot start its broker container: check that
  Docker is running.
- A test that waits for a fixed time (`sleep`) and sometimes fails: make it
  wait for the result itself instead of a duration.

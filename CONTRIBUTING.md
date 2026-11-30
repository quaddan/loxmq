<img src="src/main/resources/META-INF/resources/images/loxmq-logo.svg" alt="loxmq">

# Contributing to loxmq

Thanks for considering a contribution. This page tells you how to build the
project, run the tests and send a pull request.

## What you need

- A **Java development kit**. The required version is declared in `pom.xml`;
  the build stops with a clear message if yours does not fit.
- The **`./mvnw`** script shipped in the repository — it downloads the right
  build tool by itself, nothing to install.
- **Docker**, only for the integration tests and for building the native
  program.

## Build and run

```bash
./mvnw -DskipTests package     # build without running the tests
./mvnw quarkus:dev             # development mode with live reload
```

In development mode the dashboard is at `http://localhost:8080/`.

## Run the tests

```bash
./mvnw test                         # quick tests, a couple of minutes
./mvnw verify -Pintegration         # + tests against a real MQTT broker in Docker
```

You can keep your own `.env` file in the project folder: the quick tests do
not depend on it.

More in [TESTS.md](./TESTS.md). Building and testing the native program is
described in [NATIVE.md](./NATIVE.md).

## Code style

The code follows a few consistent habits — please keep them:

- Opening braces on their own line, and spaces inside parentheses:
  `if ( foo )`, `f( x )`.
- Loggers are created with `Logger.getLogger( MyClass.class )`.
- Text encoding is always given explicitly (`StandardCharsets.UTF_8`).
- Data holders are Java records.
- Timers use a `ScheduledExecutorService`, never a sleep loop.
- Text that comes from outside (MQTT, the REST API, the Miniserver) is written
  to a log with `LogText.oneLine( … )`, so that an entry stays on one line.
- Code, names and comments are in English.

A few more habits are checked by quick tests that read the sources; when one
fails, its message says what to change:

- a thread or an executor is created with `AppThreads.daemon( name )`;
- the reason of a failure is written with `LogText.reason( e )`, not
  `e.getMessage()` (which can be `null`);
- a page escapes text with `escapeHtml` from `js/html.js`, and loads nothing
  from outside loxmq.

Two rules that matter more than style:

1. **Do not invent protocol details.** Everything that talks to the Miniserver
   follows Loxone's official documents. If a field, a command or a code is not
   in those documents or already in the code, say so instead of guessing. When
   you change protocol code, name the document section in your commit message.
2. **Keep the native program working.** If you convert an object to or from
   JSON by hand, register its class in `NativeReflectionConfig` and cover it
   with an integration test — see [NATIVE.md](./NATIVE.md).

## Translating the web interface

All texts of the web interface are in one file:
`src/main/resources/META-INF/resources/js/i18n.js`, with one block per
language (`fr`, `en`, `de`).

- **Change a text** — edit it in the language block.
- **Add a text** — add the key to **all three** blocks, then use it in the page
  with `data-i18n="key"` (or `t('key')` in a script).
- **Add a language** — add its code to `SUPPORTED`, add a full block, and add
  its `lang.<code>` label.

A quick test (`TranslationsTest`) fails when a key is missing in one language,
defined twice, used by a page without being defined, or defined and used by
no page — when you remove a text from a page, remove its key from the three
blocks too.

In development mode, refresh the browser to see the change. For an installed
program you must rebuild and redeploy it.

## Sending a pull request

1. Fork the repository and create a branch from `main`.
2. Keep each pull request to one topic.
3. Add or update tests for what you change.
4. Run `./mvnw verify -Pintegration` before asking for a review.
5. Fill in the pull-request template.

## Code of conduct

This project follows the [Contributor Covenant](CODE_OF_CONDUCT.md). Report
unacceptable behaviour to `dev.quaddan@gmail.com`.

## License

By contributing you agree that your contribution is licensed under the
[Apache License 2.0](LICENSE).

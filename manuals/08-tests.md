# 8. Tests and build checks

**In one sentence:** the Gradle commands that prove the code works, without touching the primary, the
replica or your work database.

## Why it matters

The tests are how a change to the tool is checked. They use invented rows in throwaway databases that
the tests start for themselves. They never connect to the database of `docker-compose.yml`, so they are
safe to run in the middle of a restore.

## The commands

| Command | Runs | Needs Docker |
|---|---|---|
| `./gradlew test` | The unit tests | No |
| `./gradlew integration` | The integration tests | Yes |
| `./gradlew check` | Checkstyle, the unit tests and the integration tests | Yes |
| `./gradlew checkstyleMain` | Only the code style check of the main code | No |
| `./gradlew bootJar` | Builds `build/libs/wa-task-history-loader.jar` | No |
| `./gradlew clean` | Deletes the `build` folder | No |

Everything before a commit:

```bash
./gradlew check
```

One test class:

```bash
./gradlew test --tests '*HistoryPlannerTest'
```

```bash
./gradlew integration --tests '*RestoreIntegrationTest'
```

A build stops at the first failing test, so fix that one and run again.

## Workflow

```mermaid
flowchart LR
    A["./gradlew check"] --> B["Checkstyle<br/>code style"]
    A --> C["test<br/>unit tests, no database"]
    A --> D["integration<br/>whole operations against<br/>throwaway databases"]
    B --> E{"All green?"}
    C --> E
    D --> E
    E -- "yes" --> F["BUILD SUCCESSFUL"]
    E -- "no" --> G["Open the report,<br/>fix, run again"]
```

## What the integration tests start

```mermaid
flowchart LR
    subgraph tc["Started by the tests, removed afterwards"]
        direction TB
        A["PostgreSQL 14, container 1<br/>a stand-in replica with the real replica schema<br/>and a stand-in primary"]
        B["PostgreSQL 14, container 2<br/>a work database with a local replica"]
    end
    T["Integration tests"] --> A
    T --> B
    Y["Your work database<br/>docker-compose.yml, port 5440"]
    T -. "never" .-> Y
```

The two stand-ins are separate servers, as the replica and your machine are in real life. That is what
proves that no operation expects a work table on the replica.

## What the main integration tests prove

| Test class | Proves |
|---|---|
| `RestoreIntegrationTest` | A whole restore: a task the replica never received is rebuilt, a gap in an existing task is filled, a stale task row is brought up to date. Planning and applying twice adds nothing. A restore and its rollback create nothing on the replica. APPLY refuses the replica until it is switched on |
| `TrialIntegrationTest` | A trial changes the local replica and leaves the replica exactly as it was. The replica refuses writes during a trial. The replica is refused as target while a trial is still applied |
| `BacktestIntegrationTest` | A back-test scores the rebuilt rows against the hidden real rows for each action, and leaves every replica table exactly as it was |

## Where the reports are

| Report | File |
|---|---|
| Unit tests | `build/reports/tests/test/index.html` |
| Integration tests | `build/reports/tests/integration/index.html` |
| Checkstyle | `build/reports/checkstyle/` |

Open one on a Mac:

```bash
open build/reports/tests/integration/index.html
```

## Environment variables

None. The tests set up their own databases and never call App Insights. Variables such as
`PRIMARY_DB_HOST` in your terminal are ignored by them.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `Could not find a valid Docker environment` | Docker is not running | Start Docker, then run `./gradlew integration` again |
| A checkstyle error with a file and line number | A style rule is broken | Fix the line. The report is in `build/reports/checkstyle/` |
| `warnings found and -Werror specified` | The compiler found a warning, and the build treats warnings as errors | Fix the warning shown above the message |

---

Back to the [index](README.md)

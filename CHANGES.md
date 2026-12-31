### 1.7.0
* fix migrations with a comment after the last semicolon failing on PostgreSQL, including block comments and `:expect-results?` migrations ([#208](https://github.com/yogthos/migratus/issues/208))
* don't take `--` inside a string literal, quoted identifier, block comment, or dollar-quoted function body for a comment, and keep the indentation of multi-line literals
* don't drop SQL that's on the same line as a `--;;` separator, and don't execute sections that contain only comments
* behaviour change: throw when the migration table can't be reserved for a reason other than another instance having reserved it, such as a missing permission, a read-only connection or a failed spec, instead of returning `:ignore` without running any migrations ([#241](https://github.com/yogthos/migratus/issues/241))
* fix migrations being ignored when `:migration-table-name` contains a slash
* throw the error that made a migration fail on PostgreSQL, rather than "current transaction is aborted"
* fix `:modify-sql-fn` returning several statements for the init script or the migration table
* fix `:expect-results?` with CRLF line endings, and with `:command-separator`
* fix `destroy` and `create-squash` also deleting migrations whose name ends with the given one, e.g. `create-foo` for `foo`, and not finding names that contain underscores or capitals
* fix `create-squash` deleting migration files before finding out that a later one isn't applied, deleting migrations outside the range that share a name with one inside, and creating files without an id when there's nothing in the range
* log an error rather than throw a `NullPointerException` when the init script is missing from a jar
* fix `rollback` taking the first rather than the last migration when several have the same applied time, as on MySQL ([#248](https://github.com/yogthos/migratus/issues/248))
* use `:parent-migration-dir` for `init`, `migrate`, `destroy` and listing migrations as well, before the classpath ([#268](https://github.com/yogthos/migratus/issues/268))
* match `:exclude-scripts` against the path relative to the migration directory as well as the file name ([#282](https://github.com/yogthos/migratus/issues/282))
* add `:future-days` and `:timestamp` options to `create`. Behaviour change: `migrate` skips migrations whose id is a timestamp in the future ([#243](https://github.com/yogthos/migratus/issues/243))
* add `rollback-steps` and `rollback-last-run`, and `--steps` and `--last-run` for the `rollback` CLI command. Behaviour change: `migrate` creates two tables to keep track of what it applied ([#35](https://github.com/yogthos/migratus/issues/35))
* fix the `--until-just-before` and `--until-just-after` CLI options throwing a `ClassCastException`
* the CLI also takes its configuration from environment variables and from an EDN map given as `--config`, see [the README](README.md#using-migratus-from-the-command-line). Configuration files are read as plain EDN, so `#=` isn't evaluated anymore ([#240](https://github.com/yogthos/migratus/issues/240))
* add a `status` CLI command, `migratus.core/migration-status`, and an example project for PostgreSQL ([#240](https://github.com/yogthos/migratus/issues/240))
* fix `--help` for CLI commands. `reset --help` used to reset the database
* behaviour change: the CLI exits with 1 for an unknown command, option or argument, or a migration that failed, instead of 0. Unknown options for `init`, `reset` and `create` are no longer ignored: `reset --dry-run` used to reset the database
* the CLI reports ids given to `up` and `down` that aren't numbers, or that aren't in the migration directory
* fix `migrate` and `up` returning `:failure`, without applying the remaining migrations, if another instance applied one of them in the meantime
* fix instances that are started at the same time failing to create the migration table, or to add columns to it
* fix `rollback-steps`, `rollback-last-run`, `rollback-until-just-after` and `down` skipping a migration, and carrying on with earlier ones, if the table was reserved. They stop and return `:ignore`, and so does `reset`, without migrating
* `init` returns `:failure` if the init script isn't found
* log a warning if the migration directory isn't found, or a migration can't be rolled back since it isn't in there
* fix the CLI on Jolt, and log messages running into each other on the JVM
* allow `:migration-dir` to be an absolute path
* fix the `list` CLI command always showing repeatable migrations as pending, listing migrations in no particular order, printing EDN that can't be read, and failing with databases that don't return a `java.util.Date`
* fix `squashing-list` and `create-squash` failing if there's a repeatable migration in the range
* don't log the credentials in a `:jdbcUrl`
* fix `:migrate-in-transaction?` not rolling back the whole batch on Jolt

### 1.6.9
* move the EDN migration body into the named fn `migratus.migration.edn/make-edn-migration`, which `make-migration* :edn` now delegates to (behaviour unchanged), so a tree-shaking build such as Jolt's can allow-list its dynamic lookup by name via `:jolt/tree-shake {:allow-dynamic [migratus.migration.edn/make-edn-migration]}` instead of replacing the namespace ([#284](https://github.com/yogthos/migratus/pull/284))
* switch CI from CircleCI/Travis to GitHub Actions, running the suite on Clojure 1.10/1.11 across JDK 8/11/17 ([#285](https://github.com/yogthos/migratus/pull/285))

### 1.6.8
* add repeatable migrations (marked by `-- :repeatable`/`:repeatable? true` in the file content, checksum-tracked, always run last in a batch) ([#274](https://github.com/yogthos/migratus/issues/274))
* add `:migrate-in-transaction?` to run a whole batch of pending migrations in a single transaction, rolling back the entire batch on failure ([#274](https://github.com/yogthos/migratus/issues/274))
* the new `Store` protocol methods (`repeatable-checksums`, `migrate-repeatable-up`, `clear-repeatable-checksums`, `execute-in-tx`) are only called when the corresponding feature is used, so existing custom stores keep working unchanged

### 1.6.7
* parse init script into statements so multiple `--;;` separated statements work across JDBC drivers ([#93](https://github.com/yogthos/migratus/issues/93))

### 1.6.6
* [fix mark-not-complete to pass keyword table name](https://github.com/yogthos/migratus/pull/280)

### 1.6.5
* [handle race condition in tests](https://github.com/yogthos/migratus/pull/278)

### 1.6.4
* [Resolve reflection warnings](https://github.com/yogthos/migratus/pull/275)

### 1.6.3
* add tools.cli to project.clj

### 1.6.2
* add dependency for clojure.data.json, bump up next-jdbc to 1.3.955

### 1.6.1
* [Add functionality for squashing migrations](https://github.com/yogthos/migratus/pull/271)

### 1.6.0
* [Warn on multiple statements without delimiter](https://github.com/yogthos/migratus/pull/270)

### 1.5.9
* [Fix bug in sanitizing in-line comments](https://github.com/yogthos/migratus/pull/269)

### 1.5.8
* fix for resolving the migration path from a jar on Windows

### 1.5.7
* add exclusion for `parse-long` in `migratus.cli`

### 1.5.6
* [Fix spec problem for next.jdbc.sql/insert! and next.jdbc.sql/delete! ](https://github.com/yogthos/migratus/pull/262)

### 1.5.5
* [allow migrations when next.jdbc.transaction/*nested-tx* is set to :prohibit](https://github.com/yogthos/migratus/pull/261)

### 1.5.4
* [handle connnection in no-tx mode](https://github.com/yogthos/migratus/pull/254)
* [allow externally managed connections](https://github.com/yogthos/migratus/pull/256)

### 1.5.3
* [support for listing migration logs](https://github.com/yogthos/migratus/pull/251)
  
### 1.5.2
* [CLI options](https://github.com/yogthos/migratus/pull/244)
* [logging improvements](https://github.com/yogthos/migratus/pull/245)

### 1.5.1
fixed handling lazy for in migration creation

### 1.5.0
return the names when creating migrations with `migratus.core/create`

### 1.4.9
[Fix error if any migration lacked an applied date](https://github.com/yogthos/migratus/pull/237)

### 1.4.8
[Re-throw connection error](https://github.com/yogthos/migratus/pull/236)

### 1.4.7
[update rollback behavior to roll back last applied migration when no arguments provided](https://github.com/yogthos/migratus/issues/199)

### 1.4.6

[ability to exclude scripts based on globs](https://github.com/yogthos/migratus/pull/232)

### 1.4.5
[remove sanitation of migration table name](https://github.com/yogthos/migratus/pull/231)

### 1.4.0

new feature: Run basic tests against PostgreSQL using testcontainers

new feature: Circle CI matrix runner - run against multiple clojure and jdk versions

new feature: Circle CI junit reports, run tests with kaocha

bug fix: [Pass :connection and :datasource through :db](https://github.com/yogthos/migratus/issues/181)

enhancement: [Upgrade to next.jdbc 1.2.790 - Can pass {:connection-uri ...}](https://github.com/yogthos/migratus/issues/221)

### 1.3.8

new feature: [Provide deps.edn and kaocha test runner](https://github.com/yogthos/migratus/pull/212)

new feature: [Port migratus to next.jdbc](https://github.com/yogthos/migratus/pull/214)

### 1.3.7

new feature: [Multi migration dirs](https://github.com/yogthos/migratus/pull/210)

### 1.3.6

feature: [:transaction? config flag to toggle whether migrations happen within a transaction](https://github.com/yogthos/migratus/pull/209)

### 1.3.5

new fearture: [rollback-until-just-after function](https://github.com/yogthos/migratus/pull/201)

### 1.3.4

new feature: [property substitution](https://github.com/yogthos/migratus/pull/198)

### 1.3.3

type hint for the data source, updated dependencies

### 1.3.2

[Don't log value of :connection-uri in db-spec](https://github.com/yogthos/migratus/pull/193)

### 1.3.1

[skip logging connection-uri on connection failure to avoid logging passwords](https://github.com/yogthos/migratus/pull/192)

### 1.3.0

[Wrap modify-sql-fn to support returning a sequence](https://github.com/yogthos/migratus/pull/187)

### 1.2.9

[Fix DB connection leak in select-migrations](https://github.com/yogthos/migratus/pull/186)

### 1.2.8

fix for checking whether table exists when using the latest pg driver

### 1.2.7

allow subfolders inside the migrations folder [PR 176](https://github.com/yogthos/migratus/pull/176)

### 1.2.6

improved error reporting for invalid migation file names

### 1.2.5

fixed error for transactional mode.

### 1.2.4

[support for passing in an existing connection](https://github.com/yogthos/migratus/pull/172)

### 1.2.3

censor passworrd in logs [PR 166](https://github.com/yogthos/migratus/pull/166)

### 1.2.2

fix doc strings, [file system lookup for pending migrations](https://github.com/yogthos/migratus/commit/6bd8948b452a4ba909e1f978f7a33422e47b3d9e)

### 1.2.1

type hints for compiling with Graal

### 1.1.1

[pr](https://github.com/yogthos/migratus/pull/151) that adds the optional `-- expect` sanity check in migrations
[pr](https://github.com/yogthos/migratus/pull/150) that adds `:tx-handles-ddl?` flag that skips the automatic down that occurs on exception

### 1.1.0

- switched to use `db-do-commands` when applying migrations to address [issue 149](https://github.com/yogthos/migratus/issues/149)

### 1.0.9

[PR 144](https://github.com/yogthos/migratus/pull/144) removed \n in SQL to also allow windows line terminators.

### 1.0.8

alter migration function to return nil if successful, `:ignore` or `:failure` when migrations are incomplete.
Add support for Thread cancellation during migrations.
Tests added for backout.

### 1.0.7

Update dependency on `org.clojure/tools.logging` to 0.4.1
Update dependency on `org.clojure/java.jdbc` to 0.7.7
Fix issue with handling directories that have spaces.

### 1.0.6

search Context classloader as fall back to system class loader for migration directory discovery

### 1.0.5
### 1.0.4

updated `migratus.migrations/timestamp` to use UTC

### 1.0.3

updated `pending-list` function to use `log/debug` as well as return names of the migrations as a vector.

### 0.9.2

### 0.9.2

Changedd `datetime` to `timestamp` as it's supported by more databases.

### 0.9.1

#### features

As of version 0.9.1 Migratus writes a human-readable description, and timestamp when the migration was applied.
This is a breaking change, as the schema for the migration table has changed. Users upgrading from pervious versions
need the following additional columns in the migrations table:

```clojure
[:applied "timestamp" "" ""]
[:description "VARCHAR(1024)" "" ""]
```

or

```sql
ALTER TABLE migratus.schema_migrations ADD COLUMN description varchar(1024);
--;;
ALTER TABLE migratus.schema_migrations ADD COLUMN applied timestamp with time zone;
```

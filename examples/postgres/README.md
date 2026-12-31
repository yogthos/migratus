# Example using Migratus with PostgreSQL

This project uses the Migratus CLI to apply the migrations in `resources/migrations` to a PostgreSQL database.

## Set up a database

Skip this if you have one already. This runs [PostgreSQL](https://hub.docker.com/_/postgres/) in a container, with
the database and password that are in `migratus.edn`:

```shell
docker run --name migratus-pg --detach -p 5432:5432 \
    -e POSTGRES_PASSWORD=migrate-me \
    -e POSTGRES_DB=migratus_example_db \
    postgres:latest

# to remove it, along with its data, once you're done
docker container rm --force --volumes migratus-pg
```

## Run Migratus

The `:migratus` alias in `deps.edn` runs the CLI. `migratus.sh` and the [babashka](https://babashka.org/) task in
`bb.edn` are shorthands for it, so these all do the same:

```shell
clojure -M:migratus status
./migratus.sh status
bb migratus status
```

Try applying the migration, and rolling it back:

```shell
./migratus.sh migrate
./migratus.sh status
./migratus.sh rollback
```

and adding one of your own to `resources/migrations`:

```shell
./migratus.sh create add-user-name
```

## Configure it

The configuration is in `migratus.edn`. Environment variables take precedence over it, e.g. to use another database:

```shell
export MIGRATUS_DB_SPEC='{:host "db.example.org" :password "..."}'
./migratus.sh status --show-config
```

See the [Migratus README](../../README.md#using-migratus-from-the-command-line) for the other variables and options.

#!/bin/sh

# Runs a migratus command, e.g. ./migratus.sh status
exec clojure -M:migratus "$@"

#!/bin/sh
exec java -cp /tmp/opencode/verify/postgresql-jdbc.jar:/tmp/opencode/verify/classes DbTool "$@"

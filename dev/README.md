# Dev data

`gradlew devRun` copies `dev/nodes/` (towns, buildings, war) and `map/nodes/world.json` (territories) into `run/nodes/` the first time it starts, when `run/nodes/` does not exist yet. Later launches keep whatever you changed locally. Delete `run/nodes/` to start over from this data.

This is a fixed snapshot for testing, separate from the map site's data. Town spawns are set to y 64 so they land on the dev superflat, and there are no running attacks. Edit these files only when the test data itself should change.

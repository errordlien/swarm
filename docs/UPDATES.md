# New versions of what Swarm uses

1. **Dependabot** (`.github/dependabot.yml`) looks for new versions every
   weekday at 5 am Brisbane time and opens a pull request once one is three days
   old. It covers the libraries and build tools of both apps and the server,
   and the GitHub actions.
2. **CI** builds and tests both apps, as for any pull request.
3. **`merge-updates.yml`** merges the pull request if CI passed. It then runs CI
   on `main`, because two updates can each be fine and still not work together,
   and publishes the nightly and the server image if that passes too. If CI failed on the pull request
   twice, it leaves a comment and the old version stays. If it fails on `main`,
   it opens an issue and publishes nothing.

It doesn't merge, and comments to say so:

- a new major version (the Compose BOM, numbered by date, doesn't count);
- a new minor version of iroh, because no test links a new Swarm with an older
  one;
- the Matrix encryption library, `crypto-android`. CI fails until
  `desktop/scripts/build-crypto.sh` has the same version and its commit, because
  Windows builds the other half from source;
- anything that changes `.github/workflows`, which GitHub doesn't let a workflow
  merge;
- anything that changes Swarm's own version.

The sandbox that runs code in Docker on a PC isn't found by Dependabot. It's an
image that Honeycomb's CI publishes when its `internal/sandbox/image` changes.
`DockerCode.IMAGE` names it: run `go run ./internal/sandbox/tag` in Honeycomb's
`main`, and change it by hand, together with whatever `DockerCode.kt` has to do
differently, as both start the same `run.py`. To test it with real Docker, set
`SWARM_SANDBOX` to the image and run `DockerCodeTest`.

A pull request that someone has pushed to is theirs to merge.

Actions are pinned to a commit, with the version in a comment beside it. Keep
that when adding one: a tag can be moved to other code later.

Nothing here tests Swarm on a phone, or against a real model or tool server.

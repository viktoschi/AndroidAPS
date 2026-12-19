# AAPS+

AAPS+ is [AndroidAPS](https://github.com/nightscout/AndroidAPS) plus a short stack of commits on `main`, rebased onto
each upstream release.

## Therapy safety

Therapy safety overrides every other goal: an overdose can kill.

- For a change that can alter dosing, trace it through every stage it touches: dosing decision (`APS`, `Loop` or a
  user dialog) → `ConstraintsChecker` → `CommandQueue` → `Pump` driver → `PumpSync`. Account for units, time, stale
  or missing data, and retries.
- Treat delivery as uncertain until the pump confirms it, and make a retry unable to deliver twice. When inputs or
  delivery state cannot be trusted, use the established safe fallback.
- Keep upstream's safety constraints and confirmations on every path that reaches the pump.

## Three ways to do harm

1. **Delivering insulin.** Send delivery commands only to the virtual pump, a pump emulator, or a bench pump verified
   to be connected to no one.
2. **Erasing therapy data.** A build installs over stock AAPS, whose application id it shares. Install builds and run
   instrumented tests on an emulator you started: the tests clear the app's settings. Use a physical device only for
   hardware-dependent behaviour, and update it only with `adb install -r` of a build whose `DATABASE_VERSION` is at
   least the installed one: an uninstall or a database downgrade erases its therapy settings and records.
3. **Posting upstream.** Post issues, comments and pull requests only to this fork, with `gh -R`: the checkout also
   has an `upstream` remote. Bring a bug in upstream code to the maintainer with its evidence, and leave the code as
   it is until they decide.

## Upstream is the base

Put new work in its own module. Edit an upstream file only to wire that work in, or to add a seam it cannot work
without, written so upstream could accept it: every such edit conflicts on every rebase.

## Code

Default to no comment. Write one only for a constraint, external quirk or invariant the code cannot show, in 1–4
lines.

## Verifying

- Pick the unit-test task by module type, because a root-level task skips every module that lacks it:
  `testFullDebugUnitTest` for `:app` and `:wear`, `testDebugUnitTest` for an Android library, and
  `testAndroidHostTest` (`androidHostTest`) and `jvmTest` (`commonTest`) for a multiplatform module.
- Test observable behaviour against expectations justified independently of the code. A new test goes red without the
  change it covers, and a bug fix carries one whenever the failure reproduces in a test. For therapy logic, cover
  dosing boundaries, invalid inputs and failure paths.
- Run changed dosing behaviour in simulation or replay. For a UI change, drive the affected flow on an emulator and
  inspect the rendered screen.

## Pull requests and issues

- Pull request titles follow Conventional Commits.
- One concern per pull request. A production change found during test, CI or build work gets its own.
- A pull request states what changed, why, what was verified and what remains uncertain; CI is the record of build
  and test results.
- Narrow, defer or split an issue's scope and say so. New requirements or blocking dependencies need the maintainer's
  agreement.
- When the plan or the issue turns out to be wrong, stop and propose a correction.
- Commit durable tests and maintained tooling only.

## Read first

- Before rebasing `main` onto a new upstream release: [docs/rebasing.md](docs/rebasing.md)
- Before work on a pump driver or its emulator: [docs/pump-drivers.md](docs/pump-drivers.md)
- Before work on the overview screen: [docs/overview.md](docs/overview.md)

## Documentation

AAPS+'s documents go in `docs/`; `_docs/` is upstream's. Add one only for durable information that source,
configuration and existing documents do not already hold.

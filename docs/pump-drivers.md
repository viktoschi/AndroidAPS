# Pump drivers

- **Done** means passing upstream's [PUMP_DRIVER_ACCEPTANCE.md](../_docs/PUMP_DRIVER_ACCEPTANCE.md). The skill it
  points to is not in this repository; this document stands in for it.
- **Order of proof:** start from what is known about the pump, capture from the real pump what is not, write the
  emulator, pass the scenario tests, then test on a bench pump connected to no one.
- **What is known about a pump** is settled in this order: the maintainer's statement, what a driver relied on through
  daily therapy (for the YpsoPump, the legacy driver), what was seen on a pump, what follows from the purpose of a
  mechanism, and last what another source reports.
    - Build on what is settled. The bench is for what none of these answers.
    - Understand what a mechanism is for before listing what it did: a purpose answers cases no one recorded.
    - Evidence that contradicts a settled point goes to the maintainer as a question, and the point stands until they
      answer.
- **Module:** a new driver is its own module under `pump/` with its emulator beside it, as `pump/diaconn` and
  `pump/diaconn/emulator` are. Its upstream edits are the `include` lines in `settings.gradle` and its
  `pumpTestSources` entry in `app/build.gradle.kts`; a change to core is the seam of last resort.
- **Scenario tests** run the driver against its emulator through the real command queue. The shared scenarios are
  `AbstractPumpScenarioTest` in `app/src/androidTest/kotlin/app/aaps/e2e/scenario`, with one adapter per pump in
  `app/src/androidTestPumps/<pump>`. Build `:app:assembleFullDebug :app:assembleFullDebugAndroidTest`, then run
  `adb -s <serial> shell am instrument -w -r -e class app.aaps.e2e.<Pump>ScenarioTest info.nightscout.androidaps.test/app.aaps.runners.AapsTestRunner`.
    - Add `-e emulatorSpeed real` to look for timing faults; the default shortens the pump's actions.
    - `appKilledDuringABolus` is skipped unless it is run twice, with `-e killRestart 1` and then `-e killRestart 2`.
- **CI:** upstream's CircleCI runner is not available to the fork, so `.github/workflows/aaps-plus-pump-scenarios.yml`
  runs scenarios on one API 31 emulator with upstream's CI screen (320 x 640 at 160 dpi) on a GitHub-hosted runner.
  It takes the chosen classes from `.circleci/scenario-worker.sh`'s work list, so each class runs in its parts and
  then its restart pair on the same emulator, and then runs the chosen `AbstractPumpUiTest` classes. A manual run
  takes the classes as inputs. A failed run keeps an artifact with the logcat of each failed test, every `RetryRule:`
  line and the whole logcat.
- **A scenario whose fault never fired passes and proves nothing.** Confirm in the log that the fault fired.
- **When a scenario fails,** decide first whether the emulator guesses or the driver is wrong, and settle it on the
  real pump.
- **Report a wrong result with an assertion.** `RetryRule` reruns a test after any other exception, so the failure
  shows only as a `RetryRule:` line in logcat.
- **A lost answer is an unknown outcome** at every layer, the transport and its message helpers included (acceptance
  D7, S4 to S6). A pump's answer is a result type with its own no-answer case. An answer gets a name, and a refusal
  counts as the pump having done nothing, when that is known in the sense above.
- **When reviewing a driver change,** hold it to these as well as to its tests, which share their author's beliefs:
    - A comment or pull request that cites a fact or a `file:line` says only what that source says.
    - A dose limit or plausibility bound that no fact records is labelled as chosen, and the pull request lists it as
      a decision for the maintainer.
    - A result whose name or documentation says what the pump did rests on something known in the sense above.
    - Ask what each result and each report line tells its reader when the run did not go to plan: list the end states,
      and change one interlock at a time to see which test notices.
- **`activePlugin.activePump` is the insulin-concentration wrapper.** The driver itself is `activePumpInternal`.
- **YpsoPump:** how the pump behaves over BLE, and how far each statement can be trusted, is in
  [ypsopump-protocol.md](ypsopump-protocol.md).

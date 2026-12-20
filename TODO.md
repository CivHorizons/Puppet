# Puppet improvements

From the developer-experience brainstorm of 2026-12-20. Done means built and tested on the Horizons dev server, unless
it says otherwise.

## Done

- [x] 1. Reload scenarios without restarting: scenarios load in their own class loader; `puppet.sh reload`,
  `/scenarios reload`, and a Reload button on the Scenarios page
- [x] 2. Watch mode: the server reloads after each recompile; `puppet.sh watch` reruns the suites that changed
- [x] 3. `./gradlew runScenarios`: on the running dev server, or on a headless server it starts and stops; JUnit XML in
  `build/test-results/runScenarios`; fails the build on a failure
- [x] 4. Clickable failures: each failure names `path:line` of the failing step
- [x] 5. JUnit engine (`junit-engine/`, `./gradlew scenarioTest`): suites as test classes, `--tests` picks a suite or
  one scenario, failures link to their line
- [x] 6. Steps on the puppet: `owner.walk(NEAR)`; shadowing a Puppet step is a compile error
- [x] 7. `Pos` positions, named spots, `puppet(role, near = other)`
- [x] 8. Page assertions: `PageView` with `expectText`, `expectShown`, `expectClickable`, `selectorFor`,
  `expectNothingBoundTo`
- [x] 9. Time control (Puppet only): `ownWorld = true`, `pauseWorld`, `resumeWorld`, `advanceTicks`, `advanceGameTime`
- [x] 10. Filters: `--suite`, `--match`, `--failed`
- [x] 11. `--repeat N` with a flaky report
- [x] 12. Failure snapshots: puppets' positions, pages and last messages, and the area's blocks, in
  `scenario-results/failures/`
- [x] 13. Catalog hooks: `beforeRun`, `afterScenario`, `afterRun` (Horizons doesn't use them)
- [x] 14. README
- [x] 15. Example plugin, `example/`, which is also the smoke test: `./gradlew -p example runScenarios`
- [x] 16. `puppet.sh` needs only bash and curl; `runScenarios` and `scenarioTest` cover the Gradle path

## Still to do

- [x] Run icons in IDEA: IDEA ignores `@Testable` on an interface, so suites carry `@Scenarios` (meta-annotated
  `@Testable`); running one from IDEA goes through `scenarioTest` to the dev server
- [x] Click the Scenarios page's Reload button in game (through a puppet given Admin for the test)
- [x] Update the Horizons server skill doc (`.claude/skills/server/SKILL.md`) for the new API, `scenarioTest`,
  `runScenarios`, reload and watch
- [x] Update the Puppet memories: the plugin's API and the publishing TODO

## Later

- [x] Each scenario runs alone from IDEA: scenarios are `@Scenario` functions named by backticked sentences, found by
  reflection; six Horizons scenarios and the example's three were reworded to drop `/ < >` from their names
- [x] `scenarioTest` and IDE run icons work with no dev server up: `runServer` runs the picked scenarios headless and
  the engine reports what it wrote

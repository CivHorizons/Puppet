# Puppet

Puppet tests a Hytale server plugin on a local dev server with **puppets**: fake players the server treats as real
ones. Scenarios script what the puppets do and check what the server did, in a throwaway flat world.

```kotlin
@Scenario
fun `hello with a name greets that player, and nobody else`() = scenario {
    val alice = puppet("Alice")
    val bob = puppet("Bob", near = alice)
    val carol = puppet("Carol", near = alice)

    alice.command("hello ${bob.name}")
    bob.expectChatText("${alice.name} says hello!")
    carol.expectNoChatText("says hello")
}
```

Puppet is for development only. Never install it on a real server.

## Setting up

Puppet comes as a Gradle plugin that works with [hytale-tools](https://github.com/AzureDoom/hytale-tools)'
`runServer`. It is published on GitHub Packages, which needs a login even for public packages. Create a
[classic personal access token](https://github.com/settings/tokens/new?scopes=read:packages) with the
`read:packages` scope, and put it in the `gradle.properties` of your Gradle home (`~/.gradle`):

```properties
GitHubPackagesUsername=your-github-name
GitHubPackagesPassword=your-token
```

Then tell Gradle where to find Puppet:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        maven("https://maven.pkg.github.com/civhorizons/puppet") {
            name = "GitHubPackages"
            credentials(PasswordCredentials::class)
        }
    }
}
```

```kotlin
// build.gradle.kts
plugins {
    kotlin("jvm") version "2.3.0"
    id("com.azuredoom.hytale-tools") version "1.0.54"
    id("net.civhorizons.puppet") version "0.1.0"
}

repositories {
    mavenCentral()
    maven("https://maven.pkg.github.com/civhorizons/puppet") {
        name = "GitHubPackages"
        credentials(PasswordCredentials::class)
    }
}

puppet {
    // The class that lists your scenario suites
    catalog = "com.example.myplugin.MyScenarios"
}
```

The plugin adds a `scenario` source set, `src/scenario/kotlin`, which compiles against your plugin and Puppet. None
of it goes into your plugin's jar. `runServer` loads Puppet and your scenarios along with your plugin.

List your suites in the catalog:

```kotlin
class MyScenarios : ScenarioCatalog {
    override fun register(scenarios: ScenarioRegistry) {
        scenarios.suite(HelloScenarios())
    }
}
```

`example/` is a complete plugin with one command and one suite. Copy it to start. It is also Puppet's smoke test:
`./gradlew -p example runScenarios`.

## Writing scenarios

A suite is a class of related scenarios, and each scenario is a function of it marked `@Scenario`, which returns
what `scenario { }` builds:

```kotlin
@Scenarios
class HelloScenarios : ScenarioSuite {

    @Scenario
    fun `hello on its own greets you by name`() = scenario {
        val player = puppet("Player")
        player.command("hello")
        player.expectChatText("Hello, ${player.name}!")
    }
}
```

The function's name is the scenario's name, so write it as a sentence in backticks. The JVM doesn't allow
`. ; [ ] / < > : \` in it, so write `/hello <name>` as "hello with a name". Scenarios are listed and run in the order
they're written.

IDEs show a run icon beside each `@Scenario` function, to run it alone, and beside each `@Scenarios` class, to run
the whole suite. Both run through `scenarioTest` on the dev server.

Every step blocks until it is done, so a scenario reads from top to bottom. Each step is recorded, and the first
failure ends the scenario.

### Puppets

`puppet("Role")` connects a puppet and returns an `Actor`. Its name gets the run's tag added, such as `Player_3f9w0`,
and it gets a fresh UUID, so nothing carries over from earlier runs. What a puppet does is a step on its `Actor`:

| | |
|---|---|
| Blocks | `place`, `tryPlace`, `breakBlock`, `hit`, `hitUntilBroken`, `use` |
| Inventory | `hold`, `give`, `count`, `clearInventory`, `expectCarrying` |
| Moving | `walk`, `teleport`, `rejoin`, `attack` |
| Chat | `say`, `command`, `expectChat` (by translation key), `expectChatText`, `expectNoChat`, `expectNoChatText` |
| Notifications | `expectNotification` (by translation key), `expectNotificationText`, `expectNoNotification`, `notifications` |
| Titles | `expectTitle` (by translation key), `expectTitleText`, `expectNoTitle` |
| HUDs | `expectHud`, `expectNoHud`, `hud` |
| Map | `expectMarker`, `expectNoMarker`, `markers`, `expectMapUpdate` |
| Pages | `click`, `closePage`, `expectPage`, `expectNoPage`, `page` |

### Positions

Positions are `Pos`es relative to the scenario's own patch of ground, where y = 1 stands on the ground. Name the spots
a suite uses instead of repeating numbers:

```kotlin
val BLOCK = pos(0, 1, 0)
val FAR = pos(25, 1, 0)

val owner = puppet("Owner", pos(-2, 1, -3))
val member = puppet("Member", near = owner)   // a free spot a couple of blocks away
owner.place("Rock_Stone_Brick", BLOCK)
expectBlock(BLOCK.offset(dz = 1), null)
```

Each running scenario has its own 49 by 49 block area. Blocks built there are cleared afterwards, and any damage to
the ground is repaired.

### Pages

`expectPage` returns a `PageView` of the puppet's open page, which always shows the page as it is now. Its `expect`
steps wait for the page to fill in:

```kotlin
val page = owner.expectPage("SurveillanceTabPage")
page.expectText("#BlockList[0] #Name", "Front Gate")
page.expectShown("#RenameSection", shown = false)
owner.click(page.selectorFor(group.uuid.toString(), "#SidebarGroupList["))
```

### HUDs, notifications and the map

`expectHud` returns a `HudView` of one of the puppet's custom HUDs, by its key. It reads and checks like a `PageView`:

```kotlin
val hud = owner.expectHud("MyPlugin:Status")
hud.expectText("#Mode", "Fortify")
hud.expectShown("#Warning", shown = false)
owner.expectNoHud("MyPlugin:Progress")
```

A notification's event has its style, its second line and its tag. The game shows only the latest notification of each
tag, so sending the same tag again doesn't fill the screen.

Markers are the ones on both the map and the compass. Other players are `Player-<uuid>`:

```kotlin
owner.expectMarker("Player-${member.uuid}")
owner.expectNoMarker("Player-${stranger.uuid}")
owner.expectMapUpdate(BLOCK)   // the map over this block was drawn again
```

### Your plugin's own steps

Steps for your plugin's features go in interfaces that extend `ScenarioContext`. A step that a puppet takes is an
extension on `Actor`. Combine the interfaces in a context class, and give your suites a `scenario` function that uses
it:

```kotlin
interface GroupSteps : ScenarioContext {
    fun Actor.createGroup(name: String, vararg members: Actor): Group = action("$name creates group $name") { ... }
    fun expectMember(group: Group, actor: Actor) = eventually("${actor.name} is in ${group.name}", explain = { ... }) { ... }
}

class MyScenarioContext(base: ScenarioContext) : ScenarioContext by base, GroupSteps

fun scenario(body: MyScenarioContext.() -> Unit): ScenarioScript =
    net.civhorizons.puppet.scenario.scenario(::MyScenarioContext, body)
```

Build steps from `action` (do something), `expect` (check something), `eventually` (wait for something), `at`
(a world position), `onWorld` (run on the world thread) and `onCleanUp` (undo setup when the scenario ends). If a later
Puppet version adds a step with the same name as one of yours, the Gradle plugin makes that a compile error, so a
step never gets replaced without you noticing.

### Time and worlds of their own

`pauseWorld`, `resumeWorld`, `advanceTicks` and `advanceGameTime` change the whole world. Scenarios normally share one
world, so these steps need `@Scenario(ownWorld = true)`, which gives the scenario a world to itself.

## Running scenarios

| From | |
|---|---|
| A terminal | `scripts/puppet.sh run-all`, or `run` with `--suite`, `--match "*sentry*"`, `--failed`, `--repeat 10` and `--parallel 4` |
| The game | `/scenarios` opens a page listing every scenario by suite, with run, stop and reload buttons and each step as it happens |
| Gradle or your IDE | `./gradlew scenarioTest` runs the scenarios as JUnit tests. `--tests` picks some, and the IDE shows them in its test runner. With no dev server up, it first has `runServer` run the picked scenarios on a server that stops afterwards (about 20 seconds more) |
| CI | `./gradlew runScenarios` runs every scenario and fails the build if any fail. It uses the dev server if one is running, and otherwise starts a server for the run and stops it afterwards |

`-Ppuppet.parallel=N` sets how many scenarios Gradle runs at once.

`--repeat N` reruns the same scenarios N times and reports the ones that pass only some of the time:

```
FLAKY a stranger who comes back within the cooldown sets off no second alert: passed 7 of 10
```

### Without restarting

Scenarios load in a class loader of their own, so the server picks up changes once they are compiled:

```
./gradlew compileScenarioKotlin
```

`puppet.sh watch` waits for each recompile and reruns the suites that changed. If something every suite shares
changed, such as a steps interface, it reruns them all. Changes to the plugin itself still need a restart.

### When a scenario fails

The report lists every step, names the line that failed as `path:line` (which terminals and IDEs turn into links),
and records what the scenario left behind: each puppet's position, open page and last messages, and the blocks
standing in its area.

```
FAIL a sentry alerts every member when a stranger walks in, but not the stranger (2433 ms)
    ok   Owner_3f9w0 joins at -2, 1, -3
    ...
    FAIL Expect Member_3f9w0 is told horizons-surveillance.alert.enter -> Member_3f9w0 wasn't told ...
    at /home/me/myplugin/src/scenario/kotlin/com/example/SentryAlertScenarios.kt:42
    what it left behind: /home/me/myplugin/run/scenario-results/failures/a-sentry-alerts-every-member-....txt
```

Results of the last run are also in `run/scenario-results/`: `latest.json`, `latest.xml` (JUnit), and a file for each
failure in `failures/`.

## Around a run

`ScenarioCatalog` has hooks for work that spans scenarios, such as clearing out test data:

```kotlin
override fun beforeRun() {}
override fun afterScenario(result: ScenarioResult) {}
override fun afterRun(results: List<ScenarioResult>) {}
```

## Driving puppets by hand

`puppet.sh spawn`, `do`, `say`, `events`, `page`, `huds`, `map` and `click` control puppets outside scenarios, to poke at a feature
while you build it. In the game, `/puppet` opens a page that does the same.

## The control endpoint

The server listens on `127.0.0.1:7790` (`puppet { port = ... }`, or the `PUPPET_PORT` environment variable) for
`puppet.sh`, the JUnit engine and anything else that wants to drive it. The routes are listed in `ControlServer.kt`.

## What's here

| | |
|---|---|
| `runtime/` | The Puppet server plugin: puppets, scenarios, the runner, the pages and the control endpoint |
| `gradle-plugin/` | The `net.civhorizons.puppet` Gradle plugin |
| `junit-engine/` | The JUnit Platform engine behind `scenarioTest` |
| `scripts/puppet.sh` | The command line, which needs only bash and curl |
| `example/` | A minimal plugin with scenarios |

## Releasing

Puppet follows Gitflow: work goes on feature branches from `develop`, and `main` holds the releases. `pluginVersion` in
`gradle.properties` is the only place to set the version. On `develop` it is the next release with `-SNAPSHOT` appended.

Every push to `develop` publishes that snapshot, and every `v` tag publishes a release, through the Publish workflow.

1. Branch `release/X.Y.Z` from `develop` and set the version to `X.Y.Z`, here and in the setup steps above.
2. Merge the release branch into `main`, tag the merge commit `vX.Y.Z`, and push `main` and the tag.
3. Merge the release branch back into `develop`, then set the next `-SNAPSHOT` version there.

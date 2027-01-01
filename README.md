# AdvancedCore

AdvancedCore is a Java library for Bukkit, Paper and Folia plugins. It provides
configurable rewards, persistent player data, inventory menus, player input,
commands and tab completion.

**Server owners** — Plugins such as [VotingPlugin](https://github.com/BenCodez/VotingPlugin),
[MCPerks](https://github.com/BenCodez/MCPerks) and
[GraveStonesPlus](https://github.com/BenCodez/GraveStonesPlus) bundle AdvancedCore.
You don't need to put a separate AdvancedCore JAR in your server's `plugins/` folder.

[Developer wiki](https://github.com/BenCodez/AdvancedCore/wiki) ·
[JavaDocs](https://bencodez.github.io/AdvancedCore/) ·
[Spigot](https://www.spigotmc.org/resources/advancedcore.28295/) ·
[Issues](https://github.com/BenCodez/AdvancedCore/issues)

## Embed AdvancedCore in your plugin

Use JDK 21 for these examples. They show how to package the library.
Keep your plugin's own entry point, descriptor and server API dependency
(Maven `provided` or Gradle `compileOnly`). For a working plugin, see
[MCPerks](https://github.com/BenCodez/MCPerks).

1. Choose one build tool below and merge the example into your existing build.
2. Replace `com.example.myplugin` with your plugin's unique package. Keep the
   original `com.bencodez` imports in your Java source. Shading rewrites them at build time.
3. Pin a [release](https://github.com/BenCodez/AdvancedCore/tags) and test upgrades.
   The published 3.8.5 JAR already includes SimpleAPI. These examples exclude
   transitive dependencies for this artifact to avoid bundling its libraries twice.
   Declare any additional libraries your own code uses directly.

### Maven

Run `mvn clean package` and use the shaded JAR in `target/`. Maven Shade replaces
the main artifact by default. Leave the `original-*` JAR out of your server.
The dependency uses Maven's default `compile` scope so Shade can include it.

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.example</groupId>
  <artifactId>myplugin</artifactId>
  <version>1.0</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
  </properties>

  <repositories>
    <repository>
      <id>bencodez</id>
      <url>https://nexus.bencodez.com/repository/maven-public/</url>
    </repository>
  </repositories>

  <dependencies>
    <dependency>
      <groupId>com.bencodez</groupId>
      <artifactId>advancedcore</artifactId>
      <version>3.8.5</version>
      <exclusions>
        <exclusion>
          <groupId>*</groupId>
          <artifactId>*</artifactId>
        </exclusion>
      </exclusions>
    </dependency>
  </dependencies>

  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.13.0</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-shade-plugin</artifactId>
        <version>3.6.2</version>
        <executions>
          <execution>
            <phase>package</phase>
            <goals>
              <goal>shade</goal>
            </goals>
            <configuration>
              <createDependencyReducedPom>false</createDependencyReducedPom>
              <relocations>
                <relocation>
                  <pattern>com.bencodez.advancedcore</pattern>
                  <shadedPattern>com.example.myplugin.advancedcore</shadedPattern>
                </relocation>
                <relocation>
                  <pattern>com.bencodez.simpleapi</pattern>
                  <shadedPattern>com.example.myplugin.simpleapi</shadedPattern>
                </relocation>
              </relocations>
            </configuration>
          </execution>
        </executions>
      </plugin>
    </plugins>
  </build>
</project>
```

### Gradle (Groovy DSL)

Use Gradle 8.14.3 with this `build.gradle`. Run `./gradlew clean shadowJar`
(or `gradle clean shadowJar` without a wrapper) and use the `*-all.jar` in `build/libs/`.

```groovy
plugins {
    id 'java'
    id 'com.gradleup.shadow' version '8.3.8'
}

repositories {
    maven {
        url = uri('https://nexus.bencodez.com/repository/maven-public/')
        content { includeGroup 'com.bencodez' }
    }
    mavenCentral()
}

dependencies {
    implementation('com.bencodez:advancedcore:3.8.5') {
        transitive = false
    }
}

shadowJar {
    relocate 'com.bencodez.advancedcore', 'com.example.myplugin.advancedcore'
    relocate 'com.bencodez.simpleapi', 'com.example.myplugin.simpleapi'
}
```

### Check the output

Run `jar tf path/to/your-plugin.jar`. With the example package, look for
`com/example/myplugin/advancedcore/AdvancedCorePlugin.class` and
`com/example/myplugin/simpleapi/file/YMLFile.class`. Check that neither library
also appears under its original package. See the [JAR packaging contract](docs/jar-packaging.md)
before changing dependency filters.

## Build AdvancedCore from source

From the repository root, run `mvn -B -f AdvancedCore/pom.xml package` with JDK 21.
This runs the tests and checks the packaged library in `AdvancedCore/target/`.

## Reload and shutdown behavior

Calendar checks requested by reload run on the existing background calendar timer,
so asynchronous date events are not called inline from a Bukkit or Folia owner.
Repeated requests coalesce while one check is queued or running. Shutdown waits
for admitted checks; queued callbacks skip a retired checker or replaced timer.
Normal periodic checks remain unchanged. This does not move the remaining reload
file reads off the caller, or make reload completion await all date-event listeners.

When an asynchronous `onBeforeStorageShutdown()` stage settles, storage retirement
is queued on the existing user storage worker. The completing callback can finish
its admitted storage work before the shared cache flush and native provider close.
Already completed default hooks retain their existing retirement-stage behavior.
A rejected continuation reports failure and leaves the shared runtime attached;
it does not report a successful flush. Failed or cancelled preparation still
retires accepted writes, with the preparation failure retained. No new executor,
configuration, or storage format is introduced.

Shutdown captures user-storage admission and its manager before waiting for the
calendar or consumer hook. Deferred unload can disable user loading or replace
the public manager reference without skipping that admitted manager's flush and
cleanup. The native provider is still resolved after shared retirement so a
provider replacement completed by admitted work closes its current owner.

If consumer preparation exceeds the default five-second shutdown watchdog, the
watchdog reports it and retains the existing daemon storage worker and native
provider. Preparation is acknowledged only after its callback has submitted the
final retirement task. A future becoming complete alone is insufficient because
its callbacks can still be running. After that acknowledgement, a stalled storage
retirement still receives the bounded watchdog and worker grace; terminal native
cleanup waits for the actual storage worker to terminate.

The first watchdog fences an outstanding calendar transition and immediately
interrupts its held calendar executor, even while consumer preparation remains
pending. Interruptible calendar listeners can therefore retire without waiting
for that hook. Storage admission and its native provider remain available for the
eventual checkpoint; interrupting a listener does not prove its work persisted.

A consumer hook that never settles retains its storage owner until JVM exit.
This does not block the server thread or keep the JVM alive, but an abrupt exit
cannot guarantee the pending checkpoint was persisted. Consumers must complete,
fail, or cancel their preparation stage. No new executor or polling loop is added.

## License

See [LICENSE](LICENSE).

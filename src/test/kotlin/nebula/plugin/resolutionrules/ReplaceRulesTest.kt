package nebula.plugin.resolutionrules

import com.sun.net.httpserver.HttpServer
import org.gradle.api.InvalidUserDataException
import org.gradle.api.JavaVersion
import org.gradle.testkit.runner.GradleRunner
import org.gradle.util.GradleVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.jar.JarOutputStream

internal class ReplaceRulesTest {
    @TempDir lateinit var dir: File

    private val versions = listOf("8.14.3", GradleVersion.current().version).distinct()
    private val artifacts = listOf(
        "bcprov-jdk15on:1.70",
        "bcprov-jdk15to18:1.76",
        "bcprov-jdk18on:1.78.1"
    )

    @TestFactory
    fun `one to many replacements honor every subset and declaration order`() = versions.flatMap { version ->
        listOf(false, true).map { reverse ->
            DynamicTest.dynamicTest("BC replacements Gradle $version reversed=$reverse") {
                val fixture = Fixture(File(dir, "bc-$version-$reverse"), version)
                val declarations = listOf(
                    "middle" to listOf(artifacts[0] to artifacts[1]),
                    "newest" to listOf(artifacts[0] to artifacts[2], artifacts[1] to artifacts[2])
                )
                val files = (if (reverse) declarations.reversed() else declarations).map { (name, rules) ->
                    fixture.rules(name, if (reverse) rules.reversed() else rules)
                }
                artifacts.forEach { fixture.module(it) }
                val cases = (1 until (1 shl artifacts.size)).flatMap { mask ->
                    val subset = artifacts.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
                    permutations(subset).map { it to setOf(subset.last()) }
                }
                fixture.build(files, cases)
                fixture.verify(cases)
                fixture.verify(cases, reuse = true)
            }
        }
    }

    @TestFactory
    fun `replacement targets without a rule between them can coexist`() = versions.map { version ->
        DynamicTest.dynamicTest("independent targets Gradle $version") {
            val fixture = Fixture(File(dir, "fork-$version"), version)
            artifacts.forEach { fixture.module(it) }
            val file = fixture.rules("fork", listOf(artifacts[0] to artifacts[1], artifacts[0] to artifacts[2]))
            val cases = permutations(artifacts).map { it to artifacts.drop(1).toSet() } + listOf(
                listOf(artifacts[1], artifacts[2]) to artifacts.drop(1).toSet(),
                listOf(artifacts[0], artifacts[1]) to setOf(artifacts[1]),
                listOf(artifacts[0], artifacts[2]) to setOf(artifacts[2])
            )
            fixture.build(listOf(file), cases)
            fixture.verify(cases)
        }
    }

    @TestFactory
    fun `related replacements and ordinary replacements work in multiple projects`() = versions
        .flatMap { version -> listOf(false, true).map { version to it } }
        .map { (version, isolated) -> DynamicTest.dynamicTest("replacement scope Gradle $version isolated=$isolated") {
            val fixture = Fixture(File(dir, "scope-$version-$isolated"), version)
            val related = listOf("older:1", "old:2", "middle:3", "newest:4", "successor:5")
            val ordinary = listOf("original:1", "replacement:2")
            (related + ordinary).forEach { fixture.module(it) }
            val files = listOf(
                fixture.rules("branch", listOf(related[1] to related[2], related[1] to related[3])),
                fixture.rules("related", listOf(
                    related[0] to related[1], related[2] to related[3], related[3] to related[4]
                )),
                fixture.rules("ordinary", listOf(ordinary[0] to ordinary[1], ordinary[0] to ordinary[1]))
            )
            val cases = listOf(
                related to setOf(related.last()),
                listOf(related[0], related[1], related[2]) to setOf(related[2]),
                listOf(related[1], related[3], related[4]) to setOf(related[4]),
                ordinary to setOf(ordinary.last()),
                listOf(ordinary.first()) to setOf(ordinary.first()),
                related + ordinary to setOf(related.last(), ordinary.last())
            )
            fixture.build(files, cases)
            File(fixture.directory, "settings.gradle").appendText("\ninclude 'child'\n")
            File(fixture.directory, "child").mkdirs()
            File(fixture.directory, "child/build.gradle").writeText(
                File(fixture.directory, "build.gradle").readLines()
                    .filterNot { it.trim().startsWith("dependencies { resolutionRules") }
                    .joinToString("\n").replace("uri('repo')", "uri('../repo')")
            )
            fixture.verify(cases, projects = listOf("", "child"), isolated = isolated)
            fixture.verify(cases, projects = listOf("", "child"), isolated = isolated, reuse = true)
        }
    }

    @TestFactory
    fun `excluded rules do not introduce capability conflicts`() = versions.map { version ->
        DynamicTest.dynamicTest("replacement selection Gradle $version") {
            val fixture = Fixture(File(dir, "selection-$version"), version)
            artifacts.forEach { fixture.module(it) }
            val files = listOf(
                fixture.rules("middle", listOf(artifacts[0] to artifacts[1])),
                fixture.rules("newest", listOf(artifacts[0] to artifacts[2], artifacts[1] to artifacts[2]))
            )
            val cases = listOf(
                listOf(artifacts[0], artifacts[1]) to setOf(artifacts[1]),
                listOf(artifacts[0], artifacts[2]) to setOf(artifacts[0], artifacts[2]),
                listOf(artifacts[1], artifacts[2]) to setOf(artifacts[1], artifacts[2])
            )
            fixture.build(files, cases)
            File(fixture.directory, "build.gradle").appendText("\nnebulaResolutionRules.exclude = ['newest']\n")
            fixture.verify(cases)
        }
    }

    @TestFactory
    fun `remote Maven replacements work without variant attributes`() = versions.map { version ->
        DynamicTest.dynamicTest("remote replacements Gradle $version") {
            val fixture = Fixture(File(dir, "remote-$version"), version)
            artifacts.forEach { fixture.module(it) }
            val file = fixture.rules("remote", listOf(
                artifacts[0] to artifacts[1], artifacts[0] to artifacts[2], artifacts[1] to artifacts[2]
            ))
            val cases = listOf(
                listOf(artifacts[0], artifacts[1]) to setOf(artifacts[1]),
                artifacts to setOf(artifacts.last())
            )
            fixture.build(listOf(file), cases)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                try {
                    val artifact = File(fixture.directory, exchange.requestURI.path.removePrefix("/"))
                    if (!artifact.isFile) {
                        exchange.sendResponseHeaders(404, -1)
                    } else {
                        val bytes = artifact.readBytes()
                        val head = exchange.requestMethod == "HEAD"
                        exchange.sendResponseHeaders(200, if (head) -1 else bytes.size.toLong())
                        if (!head) exchange.responseBody.write(bytes)
                    }
                } finally {
                    exchange.close()
                }
            }
            server.start()
            try {
                val buildFile = File(fixture.directory, "build.gradle")
                buildFile.writeText(buildFile.readText().replace(
                    "url = uri('repo')",
                    "url = uri('http://127.0.0.1:${server.address.port}/repo'); allowInsecureProtocol = true"
                ))
                fixture.verify(cases)
                fixture.verify(cases, reuse = true)
            } finally {
                server.stop(0)
            }
        }
    }

    @TestFactory
    fun `relocation POMs do not compete with the components they forward to`() = versions.map { version ->
        DynamicTest.dynamicTest("replacement relocations Gradle $version") {
            val fixture = Fixture(File(dir, "relocations-$version"), version)
            listOf("provider:1", "provider:2", "provider:3", "extended:1", "supplement:3", "lts:4").forEach { fixture.module(it) }
            val relocation = File(fixture.directory, "repo/org/bouncycastle/extended/2/extended-2.pom")
            relocation.parentFile.mkdirs()
            relocation.writeText("""
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.bouncycastle</groupId><artifactId>extended</artifactId><version>2</version>
                    <distributionManagement><relocation><artifactId>provider</artifactId></relocation></distributionManagement>
                </project>
            """.trimIndent())
            val bundle = File(fixture.directory, "repo/org/bouncycastle/extended/3/extended-3.pom")
            bundle.parentFile.mkdirs()
            bundle.writeText("""
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.bouncycastle</groupId><artifactId>extended</artifactId><version>3</version>
                    <packaging>pom</packaging>
                    <dependencies><dependency>
                        <groupId>org.bouncycastle</groupId><artifactId>supplement</artifactId><version>3</version>
                    </dependency></dependencies>
                </project>
            """.trimIndent())
            val file = fixture.rules("providers", listOf(
                "provider:1" to "extended:1", "provider:1" to "lts:4", "extended:1" to "lts:4"
            ))
            val cases = listOf(
                listOf("extended:2") to setOf("provider:2"),
                listOf("extended:2", "provider:3") to setOf("provider:3"),
                listOf("provider:3", "extended:2") to setOf("provider:3"),
                listOf("provider:1", "extended:1") to setOf("extended:1"),
                listOf("extended:1", "extended:2") to setOf("provider:2"),
                listOf("extended:2", "lts:4") to setOf("lts:4"),
                listOf("provider:1", "extended:3") to setOf("supplement:3")
            )
            fixture.build(listOf(file), cases)
            fixture.verify(cases)
            fixture.verify(cases, reuse = true)
        }
    }

    @Test
    fun `repeated declarations of the same target keep using replacedBy`() {
        val rules = listOf(replacement("a", "b"), replacement("a", "b"), replacement("b", "c"))
        val replacements = ReplaceRules(rules)
        assertFalse(replacements.requiresCapabilities)
        assertEquals(rules, replacements.replacedByRules)
    }

    @Test
    fun `capability replacements reject cycles`() {
        val failure = assertThrows(InvalidUserDataException::class.java) {
            ReplaceRules(listOf(replacement("a", "b"), replacement("a", "c"), replacement("c", "a")))
        }
        assertTrue(failure.message!!.contains("probe:a -> probe:c -> probe:a"), failure.message)
    }

    private fun replacement(from: String, to: String) =
        ReplaceRule("probe:$from", "probe:$to", "fixture", "replacement fixture", "test", "2026-12-16")

    private fun <T> permutations(values: List<T>): List<List<T>> =
        if (values.isEmpty()) listOf(emptyList()) else values.flatMap { first ->
            permutations(values - first).map { listOf(first) + it }
        }

    private class Fixture(val directory: File, private val version: String) {
        init {
            directory.mkdirs()
            File(directory, "settings.gradle").writeText("rootProject.name = 'replacements'")
        }

        fun module(notation: String) {
            val (name, version) = notation.split(':')
            val location = File(directory, "repo/org/bouncycastle/$name/$version").apply { mkdirs() }
            File(location, "$name-$version.pom").writeText("""
                <project><modelVersion>4.0.0</modelVersion><groupId>org.bouncycastle</groupId><artifactId>$name</artifactId><version>$version</version></project>
            """.trimIndent())
            JarOutputStream(File(location, "$name-$version.jar").outputStream()).close()
        }

        fun rules(name: String, declarations: List<Pair<String, String>>): String {
            val file = "$name.json"
            File(directory, file).writeText(declarations.joinToString(",", "{\"replace\":[", "]}") { (from, to) ->
                """{"module":"org.bouncycastle:${from.substringBefore(':')}","with":"org.bouncycastle:${to.substringBefore(':')}","reason":"replacement fixture","author":"test","date":"2026-12-16"}"""
            })
            return file
        }

        fun build(files: List<String>, cases: List<Pair<List<String>, Set<String>>>) {
            File(directory, "build.gradle").writeText("""
                plugins { id 'com.netflix.nebula.resolution-rules' }
                repositories { maven { url = uri('repo') } }
                dependencies { resolutionRules files(${files.joinToString(",") { "'$it'" }}) }
            """.trimIndent() + "\n" + cases.mapIndexed { index, (dependencies, _) ->
                """
                    configurations.create('case$index')
                    dependencies {
                        ${dependencies.joinToString("\n") { "add('case$index', 'org.bouncycastle:$it')" }}
                    }
                    tasks.register('resolve$index', Sync) {
                        from configurations.case$index
                        into layout.buildDirectory.dir('case$index')
                    }
                """.trimIndent()
            }.joinToString("\n"))
        }

        fun verify(
            cases: List<Pair<List<String>, Set<String>>>,
            reuse: Boolean = false,
            projects: List<String> = listOf(""),
            isolated: Boolean = false
        ) {
            val tasks = projects.flatMap { project -> cases.indices.map { ":$project:resolve$it".replace("::", ":") } }
            val arguments = tasks + listOf(
                "--configuration-cache", "--configuration-cache-problems=fail", "--no-watch-fs",
                "--max-workers=2", "--stacktrace"
            ) + if (isolated) listOf("-Dorg.gradle.unsafe.isolated-projects=true", "--parallel") else emptyList()
            // Gradle 8.14 cannot run on Java 25; current-Gradle fixtures still use the matrix JDK.
            val javaFlags = if (GradleVersion.version(version) < GradleVersion.version("9.1") &&
                JavaVersion.current().majorVersion.toInt() >= 25
            ) {
                val compatibleJavaHome = System.getenv("JAVA_HOME_21_X64")
                    ?: System.getenv("JAVA_HOME_21_AARCH64")
                    ?: error("Gradle $version needs a compatible JVM: set JAVA_HOME_21_X64 or JAVA_HOME_21_AARCH64 to JDK 21")
                listOf("-Dorg.gradle.java.home=$compatibleJavaHome")
            } else emptyList()
            val result = GradleRunner.create().withProjectDir(directory).withPluginClasspath()
                .withGradleVersion(version).withArguments(arguments + javaFlags).build()
            assertTrue(result.output.contains(if (reuse) "Reusing configuration cache" else "Configuration cache entry stored"), result.output)
            projects.forEach { project ->
                cases.forEachIndexed { index, (dependencies, expected) ->
                    val files = File(directory, "$project/build/case$index").list()?.toSet().orEmpty()
                    assertEquals(expected.map { it.replace(':', '-') + ".jar" }.toSet(), files, "$project $dependencies")
                }
            }
        }
    }
}

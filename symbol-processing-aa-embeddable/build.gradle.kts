import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import com.github.jengelman.gradle.plugins.shadow.transformers.Transformer
import com.github.jengelman.gradle.plugins.shadow.transformers.TransformerContext
import java.io.InputStreamReader
import java.util.zip.ZipFile
import org.apache.tools.zip.ZipEntry
import org.apache.tools.zip.ZipOutputStream
import org.gradle.jvm.tasks.Jar

evaluationDependsOn(":kotlin-analysis-api")

val signingKey: String? by project
val signingPassword: String? by project

val aaKotlinBaseVersion = libs.versions.aa.kotlin.base.get()

plugins {
    kotlin("jvm")
    id("com.gradleup.shadow")
    `maven-publish`
    signing
}

val packedJars by configurations.creating

dependencies {
    packedJars(project(":kotlin-analysis-api", "shadow")) { isTransitive = false }
    packedJars(libs.kotlinx.coroutines.coreJvm) { isTransitive = false }
    packedJars(libs.aa.annotations) { isTransitive = false }
}

tasks.withType(Jar::class.java).configureEach {
    archiveClassifier.set("real")
}

val prefixesToRelocate =
    listOf(
        "com.fasterxml.",
        "org.codehaus.",
        "com.github.benmanes.caffeine.",
        "com.google.common.",
        "com.google.devtools.ksp.common.",
        "com.google.errorprone.",
        "com.google.gwt.",
        "com.google.j2objc.",
        "com.google.thirdparty.",
        "com.intellij.",
        "com.sun.jna.",
        "gnu.trove.",
        "io.opentelemetry.api.",
        "it.unimi.dsi.",
        "javaslang.",
        "kotlinx.collections.immutable.",
        "kotlinx.serialization.",
        "kotlinx.coroutines.",
        "_COROUTINE.",
        "org.checkerframework.",
        "org.intellij.",
        "org.jetbrains.",
        "org.picocontainer.",
        "one.util.",
        "net.jpountz.",
        "net.rubygrapefruit.",
        "FirNativeForwardDeclarationGetClassCallChecker",
    )
        .map {
            Pair(it, "ksp." + it)
        }

class AAServiceTransformer : Transformer {
    private val entries = HashMap<String, String>()

    // Names of extension points needs to be relocated, because ShadowJar does that, too.
    private val regex = Regex("\"((org\\.jetbrains\\.kotlin\\.|com\\.intellij\\.).+)\"")

    override fun canTransformResource(element: FileTreeElement): Boolean {
        return element.name.startsWith("META-INF/analysis-api/") ||
            element.name == "META-INF/extensions/compiler.xml"
    }

    override fun getName(): String {
        return "AAServiceTransformer"
    }

    override fun hasTransformedResource(): Boolean {
        return entries.isNotEmpty()
    }

    override fun modifyOutputStream(os: ZipOutputStream, preserveFileTimestamps: Boolean) {
        fun putOneEntry(path: String, content: String) {
            val entry = ZipEntry(path)
            entry.time = TransformerContext.getEntryTimestamp(preserveFileTimestamps, entry.time)
            os.putNextEntry(entry)
            os.write(content.toByteArray())
            os.closeEntry()
        }

        entries.forEach { path, original ->
            val patched = original.replace(regex, "\"ksp.$1\"")
            when {
                path.startsWith("META-INF/analysis-api/") -> {
                    val more =
                        patched.replace(
                            "\"/META-INF/extensions/compiler.xml\"",
                            "\"/META-INF/extensions/ksp_compiler.xml\"",
                        )
                    putOneEntry(path, more)
                }

                path == "META-INF/extensions/compiler.xml" -> {
                    // Keep compiler.xml the same, and patch ksp_compiler.xml.
                    putOneEntry(path, original)
                    putOneEntry("META-INF/extensions/ksp_compiler.xml", patched)
                }

                else -> {
                    putOneEntry(path, patched)
                }
            }
        }
    }

    override fun transform(context: TransformerContext) {
        val path = context.path
        val content = InputStreamReader(context.`is`).readText()
        entries[path] = content
    }
}

tasks.withType(ShadowJar::class.java).configureEach {
    archiveClassifier.set("")
    // ShadowJar picks up the `compile` configuration by default and pulls stdlib in.
    // Therefore, specifying another configuration instead.
    configurations = listOf(packedJars)
    prefixesToRelocate.forEach { (f, t) ->
        relocate(f, t) {
            fun excludeEfficiently(pattern: String) {
                if (pattern.startsWith(f)) exclude(pattern)
            }
            // Do not rename this hardcoded string in XmlReader.
            excludeEfficiently("com.intellij.projectService")

            // Do not rename Nullable and NonNull/NotNull, which are checked in Kotlin compiler.
            excludeEfficiently("org.jetbrains.annotations")
            excludeEfficiently("org.jetbrains.annotations.NotNull")
            excludeEfficiently("org.jetbrains.annotations.Nullable")
            excludeEfficiently("org.checkerframework.checker.nullness.compatqual")
            excludeEfficiently("org.checkerframework.checker.nullness.compatqual.NonNullDecl")
            excludeEfficiently("org.checkerframework.checker.nullness.compatqual.NullableDecl")
            excludeEfficiently("org.checkerframework.checker.nullness.qual")
            excludeEfficiently("org.checkerframework.checker.nullness.qual.NonNull")
            excludeEfficiently("org.checkerframework.checker.nullness.qual.Nullable")
        }
    }
    mergeServiceFiles()
    exclude("META-INF/compiler.version")
    exclude("META-INF/*.kotlin_module")
    exclude("**/module-info.class")
    exclude("javax/**")

    this.transform(AAServiceTransformer())

    // All bundled dependencies should be renamed.
    doLast {
        val multiReleasePrefix = Regex("^META-INF/versions/\\d+/")
        val validationErrors = mutableListOf<String>()
        archiveFile.get().asFile.let { file ->
            ZipFile(file).use { zipFile ->
                val invalidClasses =
                    zipFile
                        .entries()
                        .asSequence()
                        .map { it.name }
                        .filter { entryName ->
                            if (!entryName.endsWith(".class")) return@filter false

                            // Strip the META-INF prefix to prevent blocked classes from being nested under that prefix.
                            val normalized = entryName.replaceFirst(multiReleasePrefix, "")

                            // Explicitly blocked packages should never be included (takes
                            // precedence over allowed).
                            // Not explicitly allowed packages should never be included.
                            blockedPackages.contains(normalized) || !allowedPackages.contains(normalized)
                        }
                        .toList()

                validationErrors.addAll(invalidClasses)
            }
        }

        if (validationErrors.isNotEmpty()) {
            error(
                "Detected unrelocated or blocked classes: ${System.lineSeparator()}" +
                    validationErrors.joinToString(System.lineSeparator())
            )
        }
    }
}

val prefixesToRelocateStripped = prefixesToRelocate.map {
    Pair(it.first.trim('.'), it.second.trim('.'))
}

// TODO: match with Trie
fun String.replaceWithKsp() =
    prefixesToRelocateStripped.fold(this) { acc, (f, t) ->
        acc.replace("package $f", "package $t").replace("import $f", "import $t")
    }

val depSourceDir: Provider<Directory> = layout.buildDirectory.dir("source-jar")

val validPaths =
    prefixesToRelocate.map { prefix ->
        prefix.second.split('.').filter { it.isNotEmpty() }.joinToString("/")
    } +
        listOf(
            "com/google/devtools/ksp",
            "ksp/FirNativeForwardDeclarationGetClassCallChecker.class",
            "org/checkerframework/checker/nullness/compatqual/NonNullDecl.class",
            "org/checkerframework/checker/nullness/compatqual/NullableDecl.class",
            "org/checkerframework/checker/nullness/qual/NonNull.class",
            "org/checkerframework/checker/nullness/qual/Nullable.class",
            "org/jetbrains/annotations/NotNull.class",
            "org/jetbrains/annotations/Nullable.class",
        )

class Trie(paths: List<String>) {
    class TrieNode(val key: String)

    private val terminals = mutableSetOf<TrieNode>()

    private val m =
        mutableMapOf<Pair<TrieNode?, String>, TrieNode>().apply {
            paths.forEach { path ->
                var p: TrieNode? = null
                for (d in path.split("/")) {
                    p = getOrPut(Pair(p, d)) { TrieNode(d) }
                }
                terminals.add(p!!)
            }
        }

    fun contains(s: String): Boolean {
        var p: TrieNode? = null
        for (d in s.split("/")) {
            p =
                m[Pair(p, d)]?.also {
                    if (it in terminals) return true
                } ?: return false
        }
        return true
    }
}

val allowedPackages = Trie(validPaths)
val blockedPackageList = listOf("org/apache/log4j", "org/jdom")
val blockedPackages =
    Trie(
        blockedPackageList.flatMap {
            listOf(
                it,
                "ksp/$it",
            )
        }
    )

tasks.named<ShadowJar>("shadowJar").configure {
    inputs.property("validPaths", validPaths)
    inputs.property("blockedPackageList", blockedPackageList)
}

tasks.named("check").configure {
    dependsOn(tasks.shadowJar)
}

val copyDeps =
    tasks.register<Copy>("copyDeps") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        project(":kotlin-analysis-api")
            .configurations
            .getByName("depSourceJars")
            .resolve()
            .forEach {
                from(zipTree(it))
            }
        from(project(":common-util").sourceSets.main.get().allSource)
        into(depSourceDir.map { it.dir("ksp") })
    }
val sourcesJar =
    tasks.register<Jar>("sourcesJar") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        archiveClassifier.set("sources")
        from(project(":kotlin-analysis-api").sourceSets.main.get().allSource)
        from(copyDeps)
        filter { it.replaceWithKsp() }
    }
val javadocJar =
    tasks.register<Jar>("javadocJar") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        archiveClassifier.set("javadoc")
        from(project(":kotlin-analysis-api").tasks["dokkaJavadocJar"])
    }

publishing {
    publications {
        create<MavenPublication>("shadow") {
            artifactId = "symbol-processing-aa-embeddable"
            artifact(javadocJar)
            artifact(sourcesJar)
            artifact(tasks.shadowJar)
            pom {
                name.set("com.google.devtools.ksp:symbol-processing-aa-embeddable")
                description.set("KSP implementation on Kotlin Analysis API")
                withXml {
                    fun groovy.util.Node.addDependency(
                        groupId: String,
                        artifactId: String,
                        version: String,
                        scope: String = "runtime",
                    ) {
                        appendNode("dependency").apply {
                            appendNode("groupId", groupId)
                            appendNode("artifactId", artifactId)
                            appendNode("version", version)
                            appendNode("scope", scope)
                        }
                    }

                    asNode().appendNode("dependencies").apply {
                        addDependency(
                            "org.jetbrains.kotlin",
                            "kotlin-stdlib",
                            libs.versions.kotlin.stdlib.floor.get(),
                        )
                        addDependency("com.google.devtools.ksp", "symbol-processing-api", version)
                        addDependency(
                            "com.google.devtools.ksp",
                            "symbol-processing-common-deps",
                            version,
                        )
                    }
                }
            }
        }
    }
}

signing {
    isRequired = hasProperty("signingKey")
    useInMemoryPgpKeys(signingKey, signingPassword)
    sign(extensions.getByType<PublishingExtension>().publications)
}

abstract class WriteVersionSrcTask : DefaultTask() {
    @get:Input
    abstract val kotlinVersion: Property<String>

    @get:OutputDirectory
    abstract val outputResDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val metaInfDir = outputResDir.get().asFile.resolve("META-INF")
        metaInfDir.mkdirs()
        File(metaInfDir, "ksp.compiler.version").writeText(kotlinVersion.get())
    }
}

val writeVersionSrcTask =
    tasks.register<WriteVersionSrcTask>("generateKSPVersions") {
        kotlinVersion = aaKotlinBaseVersion
        outputResDir = layout.buildDirectory.dir("generated/ksp-versions/META-INF")
    }

kotlin {
    sourceSets {
        main {
            resources.srcDir(writeVersionSrcTask)
        }
    }
}

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.registerTransform
import org.gradle.process.ExecOperations
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Module written in Dafny (src/main/dafny). Building it proves every specification and then
 * translates the code to Java, so code that doesn't verify never compiles. Gradle downloads the
 * pinned Dafny release (with its own .NET and Z3) once per machine; nothing needs installing.
 */
class DafnyLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("java-library")
        val dafnyVersion = libs.findVersion("dafny").get().requiredVersion
        val (platform, checksum) = DafnyRelease.forThisMachine()

        val dafny = configurations.create("dafny") {
            isCanBeConsumed = false
            attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, DafnyRelease.UNPACKED)
        }
        dependencies {
            registerTransform(UnpackDafny::class) {
                from.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "zip")
                to.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, DafnyRelease.UNPACKED)
                parameters.sha256.set(checksum)
            }
            dafny("dafny-lang:dafny:$dafnyVersion:$platform@zip")
            "api"(libs.lib("dafny-runtime"))
        }

        val translate = tasks.register<TranslateDafny>("translateDafny") {
            group = "verification"
            description = "Proves the Dafny sources and translates them to Java."
            sources.from(fileTree("src/main/dafny") { include("**/*.dfy") })
            version.set(dafnyVersion)
            outerModule.set("com.thedirepack.constructioncalc.${project.name}")
            distribution.from(dafny)
            output.set(layout.buildDirectory.dir("generated/dafny"))
        }
        val audit = tasks.register<AuditDafny>("auditDafny") {
            group = "verification"
            description = "Audits the Dafny sources against the reviewed baseline report."
            sources.from(fileTree("src/main/dafny") { include("**/*.dfy") })
            expectedReport.set(layout.projectDirectory.file("dafny-audit.txt"))
            report.set(layout.buildDirectory.file("dafny-audit/report.txt"))
            distribution.from(dafny)
        }
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
            sourceSets.getByName("main").java.srcDir(translate.flatMap { it.output.dir("main-java") })
        }
        tasks.named("check") { dependsOn(translate, audit) }
        Unit
    }
}

/** The Dafny download for each build machine. Update the checksums with `dafny` in libs.versions.toml. */
private object DafnyRelease {
    const val UNPACKED = "dafny-unpacked"

    fun forThisMachine(): Pair<String, String> {
        val os = System.getProperty("os.name").lowercase()
        val arm = System.getProperty("os.arch") in setOf("aarch64", "arm64")
        return when {
            "windows" in os ->
                "x64-windows-2022" to "3653f05a111ca21e234709ea7b25ce96083fd6c6f10484256ba54110dbc0654d"
            "mac" in os && arm ->
                "arm64-macos-13" to "c90c75e7d5db9c6ccbb7127840dfe43f0ac938b039a7ebed146d8ead383a572f"
            "mac" in os ->
                "x64-macos-13" to "5fc0de946c5b2fad33f16bd22a5b06f4fd0dfa7f6d770284237e3f1f3ca9f73d"
            else ->
                "x64-ubuntu-22.04" to "a46a9ff7cdd720f7955854c78e95df13f4cfe6b80691b05f8654fe19e8267179"
        }
    }
}

/** Checks and unpacks the release into Gradle's shared cache, so worktrees don't each keep a copy. */
abstract class UnpackDafny : TransformAction<UnpackDafny.Parameters> {
    interface Parameters : TransformParameters {
        @get:Input val sha256: Property<String>
    }

    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val archive: Provider<FileSystemLocation>

    @get:Inject abstract val archives: ArchiveOperations
    @get:Inject abstract val files: FileSystemOperations

    override fun transform(outputs: TransformOutputs) {
        val zip = archive.get().asFile
        val digest = MessageDigest.getInstance("SHA-256").digest(zip.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(digest == parameters.sha256.get()) { "${zip.name} has checksum $digest, expected ${parameters.sha256.get()}" }
        val unpacked = outputs.dir("dafny-dist")
        files.copy {
            from(archives.zipTree(zip))
            into(unpacked)
        }
    }
}

/**
 * Fails when Dafny's audit report differs from the reviewed baseline in `dafny-audit.txt`.
 * The deliverable's Dafny sources have exactly one intentional finding: the documented JVM
 * square-root extern (`{:axiom}`). Any new axiom, assume or skipped proof changes the report and
 * fails auditDafny before it can be merged.
 */
abstract class AuditDafny : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val expectedReport: RegularFileProperty

    /** Stands in for [distribution], so the result is the same on every machine. */
    @get:OutputFile
    abstract val report: RegularFileProperty

    @get:Internal abstract val distribution: ConfigurableFileCollection

    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun audit() {
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "dafny.exe" else "dafny"
        val actualFile = report.get().asFile
        actualFile.parentFile.mkdirs()
        actualFile.delete()
        exec.exec {
            commandLine(
                listOf(
                    distribution.singleFile.resolve("dafny/$executable").path, "audit",
                    "--use-basename-for-filename",
                    "--cores", "2",
                    "--report-file", actualFile.path,
                ) + sources.files.map { it.path }.sorted(),
            )
        }
        val expected = expectedReport.get().asFile.readText().trimEnd()
        val actual = if (actualFile.exists()) actualFile.readText().trimEnd() else ""
        if (actual != expected) {
            throw GradleException(
                "Dafny audit report differs from ${expectedReport.get().asFile.name}.\n" +
                    "--- expected ---\n$expected\n--- actual ---\n$actual\n" +
                    "Review the change before updating the baseline report.",
            )
        }
    }
}

@CacheableTask
abstract class TranslateDafny : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** Stands in for [distribution], so the result is the same cache entry on every machine. */
    @get:Input abstract val version: Property<String>
    @get:Input abstract val outerModule: Property<String>
    @get:Internal abstract val distribution: ConfigurableFileCollection
    @get:OutputDirectory abstract val output: DirectoryProperty

    @get:Inject abstract val exec: ExecOperations
    @get:Inject abstract val files: FileSystemOperations

    @TaskAction
    fun translate() {
        files.delete { delete(output) }
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "dafny.exe" else "dafny"
        exec.exec {
            commandLine(
                listOf(
                    distribution.singleFile.resolve("dafny/$executable").path, "translate", "java",
                    // A solver budget, not a time limit: a proof passes or fails the same on any machine.
                    "--resource-limit", "20000000",
                    "--verification-time-limit", "0",
                    "--cores", "2",
                    "--include-runtime=false",
                    "--outer-module", outerModule.get(),
                    "--output", output.file("main").get().asFile.path,
                ) + sources.files.map { it.path }.sorted(),
            )
        }
    }
}

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.process.ExecOperations
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile
import javax.inject.Inject

/** `group:artifact:version[:classifier]` of a file that came from a Maven repository. */
fun ResolvedArtifactResult.coordinates(): String {
    val id = id.componentIdentifier as ModuleComponentIdentifier
    val plainName = "${id.module}-${id.version}"
    if (!file.name.startsWith(plainName) || file.extension != "jar") {
        throw GradleException("${id.displayName} is not a plain jar of Maven Central: ${file.name}")
    }
    return "${id.group}:${id.module}:${id.version}" + file.nameWithoutExtension.removePrefix(plainName).replaceFirst('-', ':')
}

/**
 * Writes the list of the libraries that the small jar downloads, and the folder it makes of them on a server. The work
 * is done by the plugin's own LibraryTool, so the build tries out what the server does. Fails when a library is new or
 * gone: an update can bring new ones along, and they run with all rights of the server.
 */
abstract class WriteLibraryList @Inject constructor(
    private val exec: ExecOperations,
    private val fileSystem: FileSystemOperations,
) : DefaultTask() {

    /** The classes of the library loader. */
    @get:Classpath
    abstract val loader: ConfigurableFileCollection

    @get:Input
    abstract val toolClass: Property<String>

    @get:Nested
    abstract val launcher: Property<JavaLauncher>

    /** `<use> <coordinates> <file>` per library, see [coordinates]. */
    @get:Input
    abstract val libraries: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val files: ConfigurableFileCollection

    @get:Input
    abstract val relocations: MapProperty<String, String>

    /** `group:artifact` to a class of it: a server that has the class brings the library itself. */
    @get:Input
    abstract val providedByServer: MapProperty<String, String>

    /** In git: `group:artifact` of every library that somebody has looked at. Without versions, so that updates pass. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val known: RegularFileProperty

    @get:OutputFile
    abstract val list: RegularFileProperty

    @get:OutputDirectory
    abstract val folder: DirectoryProperty

    @TaskAction
    fun write() {
        val file = known.get().asFile
        val knownNames = file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
        val names = libraries.get().map { it.split(" ")[1].split(":").take(2).joinToString(":") }.toSet()
        if (names != knownNames) {
            throw GradleException("The libraries of the jars are not those in $file."
                    + (names - knownNames).joinToString("") { "\n  new, look at what it is and add it only then: $it" }
                    + (knownNames - names).joinToString("") { "\n  gone, remove it: $it" })
        }

        val provided = providedByServer.get()
        val unused = provided.keys.toMutableSet()
        val lines = relocations.get().map { (from, to) -> "relocate $from $to" } + libraries.get().map { line ->
            val (use, coordinates, file) = line.split(" ", limit = 3)
            val module = coordinates.split(":").take(2).joinToString(":")
            unused.remove(module)
            "$use $coordinates ${provided[module] ?: "-"} $file"
        }
        if (unused.isNotEmpty()) {
            throw GradleException("Not among the libraries, so remove it from providedByServer: $unused")
        }

        fileSystem.delete { delete(folder) }
        val description = File(temporaryDir, "libraries.txt").apply { writeText(lines.joinToString("\n")) }
        exec.javaexec {
            executable = launcher.get().executablePath.asFile.path
            classpath = loader
            mainClass.set(toolClass)
            args("write", description.path, list.get().asFile.path, folder.get().asFile.path)
        }.assertNormalExitValue()
    }
}

/**
 * Fails when the small jar has anything of somebody else inside or not the list of its libraries, and when the small jar
 * and its libraries together lack a class or a service provider that the bundled jar has.
 */
abstract class VerifySmallJar : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val small: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bundled: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val list: RegularFileProperty

    /** What [WriteLibraryList] made. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val folder: DirectoryProperty

    /** Folders and files of our own. Everything else in the small jar is an error. */
    @get:Input
    abstract val own: ListProperty<String>

    /** Below one of [own], but only for libraries. */
    @get:Input
    abstract val relocatedTo: Property<String>

    @TaskAction
    fun verify() {
        val content = contentOf(small.get().asFile)
        val foreign = content.keys.filter { name ->
            own.get().none { if (it.endsWith("/")) name.startsWith(it) else name == it }
                    || name.startsWith(relocatedTo.get()) || name.endsWith(".jar")
        }
        if (foreign.isNotEmpty()) {
            throw GradleException("The small jar must not contain libraries, but has:\n  " + foreign.take(20).joinToString("\n  "))
        }

        val expected = list.get().asFile.readText()
        val inside = ZipFile(small.get().asFile).use { zip -> zip.getEntry(LIST)?.let { zip.getInputStream(it).reader().readText() } }
        if (inside != expected || expected.lines().none { it.startsWith("library ") }) {
            throw GradleException("The small jar must have the list of its libraries as $LIST, or it starts without them, but "
                    + (if (inside == null) "has none" else "has another one"))
        }

        val together = content.mapValuesTo(mutableMapOf()) { it.value.toMutableSet() }
        val libraries = expected.lines().filter { it.startsWith("library ") }.map { it.split(" ") }
        for (library in libraries.filter { it[4] == "class-path" }) {
            val (group, artifact, version) = library[1].split(":")
            val base = "${group.replace('.', '/')}/$artifact/$version/" + library[1].split(":").drop(1).joinToString("-")
            val relocated = library.firstOrNull { it.startsWith("relocated=") }?.removePrefix("relocated=")
            val jar = folder.get().file(base + (relocated?.let { "-relocated-${it.take(16)}" } ?: "") + ".jar").asFile
            contentOf(jar).forEach { (name, lines) -> together.getOrPut(name) { mutableSetOf() } += lines }
        }
        val missing = contentOf(bundled.get().asFile)
            .filter { (name, lines) -> name !in together || !together.getValue(name).containsAll(lines) }.keys +
                wholeJarsIn(bundled.get().asFile) - libraries.filter { it[4] == "file" }.map { "a jar with the SHA-256 ${it[2]}" }.toSet()
        if (missing.isNotEmpty()) {
            throw GradleException("In the bundled jar, but neither in the small jar nor in its libraries:\n  " + missing.take(20).joinToString("\n  "))
        }
    }

    private companion object {
        /** Where the library loader looks for it. */
        const val LIST = "META-INF/blockstorm/libraries.txt"
    }

    private fun wholeJarsIn(jar: File): Set<String> = ZipFile(jar).use { zip ->
        zip.entries().asSequence().filter { it.name.endsWith(".jar") }.map { entry ->
            val digest = MessageDigest.getInstance("SHA-256").digest(zip.getInputStream(entry).readBytes())
            "a jar with the SHA-256 ${HexFormat.of().formatHex(digest)}"
        }.toSet()
    }

    /** Every file with the providers it names, if it is a service file. Texts like licenses exist many times, so they count for the small jar only. */
    private fun contentOf(jar: File): Map<String, Set<String>> = ZipFile(jar).use { zip ->
        val all = jar == small.get().asFile
        zip.entries().asSequence().filter { !it.isDirectory && !it.name.endsWith("module-info.class") }
            .filter { all || it.name.endsWith(".class") || it.name.startsWith("META-INF/services/") }
            .associate { entry ->
                entry.name to if (!entry.name.startsWith("META-INF/services/")) emptySet() else
                    zip.getInputStream(entry).bufferedReader().readLines().map { it.substringBefore('#').trim() }
                        .filter { it.isNotEmpty() }.toSet()
            }
    }
}

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Copy
import org.gradle.kotlin.dsl.withGroovyBuilder

apply(plugin = "com.gradleup.shadow")

repositories {
    flatDir {
        dirs(rootProject.file("libs"))
    }
    maven(url = "https://maven.refinedev.org/public-repo")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":library-loader"))
    implementation("co.aikar:fastutil-lite:1.0")

    compileOnly("com.sk89q.worldedit:worldedit-bukkit:6.1.4-SNAPSHOT")
    compileOnly("com.sk89q:worldguard:6.0.0-SNAPSHOT") {
        exclude("org.bukkit")
        exclude("com.sk89q", "worldedit")
    }

    compileOnly("io.papermc.paper:paper-api:1.8.8-R0.1-SNAPSHOT")
    compileOnly("io.papermc.paper:paper-server:1.8.8-R0.1-SNAPSHOT")

    compileOnly("com.github.MilkBowl:VaultAPI:1.7")
    compileOnly("net.dmulloy2:ProtocolLib:5.1.0")
    compileOnly("com.wasteofplastic:askyblock:3.0.9.4")
    compileOnly("org.inventivetalent:mapmanager:1.7.2-SNAPSHOT") {
        exclude("org.inventivetalent.packetlistener")
    }

    testImplementation("junit:junit:4.13.1")

    compileOnly(rootProject.files("libs/BlocksHub-2.0.jar"))
    compileOnly(rootProject.files("libs/GriefPrevention.jar"))
    compileOnly(rootProject.files("libs/regios.jar"))
    compileOnly(rootProject.files("libs/Residence.jar"))
    compileOnly(rootProject.files("libs/plotme_core.jar"))
    compileOnly(rootProject.files("libs/BlocksHub.jar"))
    compileOnly(rootProject.files("libs/voxelsniper-5.171.0.jar"))
}

tasks.named<Copy>("processResources") {
    from("src/main/resources") {
        include("plugin.yml")
        expand(
            mapOf(
                "name" to rootProject.name,
                "version" to rootProject.version.toString()
            )
        )
    }
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
}

// Two jars: the small one downloads zstd-jni (7 MB, native code for every system) at its first start, the bundled one has it
// inside. fastutil-lite is not on Maven Central, so it is in both.
val javaToolchains = extensions.getByType<JavaToolchainService>()
val libraryTool = "com.boydti.fawe.libraries.LibraryTool"
val loaderClasses = project(":library-loader").extensions.getByType<SourceSetContainer>()["main"].output.classesDirs
val downloaded = configurations["runtimeClasspath"].incoming.artifactView {
    componentFilter { it is ModuleComponentIdentifier && !(it.group == "co.aikar" && it.module == "fastutil-lite") }
}.artifacts

val writeLibraryList by tasks.registering(WriteLibraryList::class) {
    description = "Writes the list of the libraries that the small jar downloads. Fails when one is new or gone."
    loader.from(loaderClasses)
    toolClass.set(libraryTool)
    launcher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.current()) })
    files.from(downloaded.artifactFiles)
    libraries.addAll(downloaded.resolvedArtifacts.map { resolved -> resolved.map { "CLASS_PATH ${it.coordinates()} ${it.file}" } })
    known.set(layout.projectDirectory.file("libraries.txt"))
    list.set(layout.buildDirectory.file("library-list/libraries.txt"))
    folder.set(layout.buildDirectory.dir("library-list/folder"))
}

tasks.withType<ShadowJar>().configureEach {
    destinationDirectory.set(rootProject.file("jars"))

    doLast {
        ant.withGroovyBuilder {
            "checksum"("file" to archiveFile.get().asFile)
        }
    }
}

tasks.named<ShadowJar>("shadowJar") {
    dependencies {
        include(dependency("com.github.luben:zstd-jni:1.5.7-4"))
        include(dependency("co.aikar:fastutil-lite:1.0"))
        include(project(":core"))
        include(project(":library-loader"))
    }
    archiveFileName.set("${rootProject.name}-${project.name}-${rootProject.version}-bundled.jar")
}

val smallJar by tasks.registering(ShadowJar::class) {
    description = "Builds the small jar, which downloads its libraries at the first start."
    group = "build"
    from(project.extensions.getByType<SourceSetContainer>()["main"].output)
    configurations = listOf(project.configurations["runtimeClasspath"])
    dependencies {
        include(dependency("co.aikar:fastutil-lite:1.0"))
        include(project(":core"))
        include(project(":library-loader"))
    }
    from(writeLibraryList.flatMap { it.list }) { into("META-INF/blockstorm") }
    archiveFileName.set("${rootProject.name}-${project.name}-${rootProject.version}.jar")
}

val verifySmallJar by tasks.registering(VerifySmallJar::class) {
    description = "Fails when the small jar contains a library, or lacks its list or something on it."
    small.set(smallJar.flatMap { it.archiveFile })
    bundled.set(tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile })
    list.set(writeLibraryList.flatMap { it.list })
    folder.set(writeLibraryList.flatMap { it.folder })
    relocatedTo.set("com/boydti/fawe/lib/") // nothing is renamed, so nothing may be there
    // core has the sources of LZ4, and javac makes some classes of SnakeYAML too (-Xprefer:source); it/unimi is fastutil-lite
    own.set(listOf("com/boydti/fawe/", "com/sk89q/", "net/jpountz/", "org/yaml/snakeyaml/", "it/unimi/dsi/fastutil/", "META-INF/maven/co.aikar/",
        "win32/", "linux/", "darwin/", "cn/", "de/", "es/", "fr/", "it/message.yml", "nl/", "ru/", "tr/", "LICENSE", "cs_adv.js", "plugin.yml", "config.yml",
        "fawe.properties", "META-INF/MANIFEST.MF", "META-INF/blockstorm/libraries.txt"))
}

// not part of `check`, because it needs the internet; CI runs it
tasks.register<JavaExec>("downloadLibraries") {
    description = "Lets the small jar really download its libraries from Maven Central."
    group = "verification"
    classpath(smallJar)
    mainClass.set(libraryTool)
    val target = layout.buildDirectory.dir("downloaded-libraries").get().asFile
    args("download", target.path)
    doFirst { target.deleteRecursively() }
}

tasks.named("check") {
    dependsOn(verifySmallJar)
}

tasks.named("build") {
    dependsOn(tasks.named("shadowJar"), smallJar)
}

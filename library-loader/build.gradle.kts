// A copy of the library loader of BlockStorm's plugins: nothing but Java 8, no class of FAWE and no library.
tasks.compileJava {
    options.release.set(8)
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("me.lucko:jar-relocator:1.7")
    testRuntimeOnly("org.ow2.asm:asm:9.11.1")
    testRuntimeOnly("org.ow2.asm:asm-commons:9.11.1")
}

tasks.test {
    useJUnitPlatform()
}

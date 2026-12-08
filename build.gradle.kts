plugins {
    java
    id("me.champeau.jmh") version "0.7.3"
}

group = "com.nope"
version = "0.1.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

repositories {
    mavenCentral()
}

dependencies {
    compileOnly("jakarta.servlet:jakarta.servlet-api:6.1.0")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Xmx512m")
    testLogging {
        events("passed", "failed", "skipped")
    }
}

val demoJar by tasks.registering(Jar::class) {
    archiveFileName.set("nope-demo.jar")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "com.nope.NopeDemoServer"
    }
    from(sourceSets.main.get().output)
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })
}

tasks.assemble {
    dependsOn(demoJar)
}

tasks.register("stage") {
    dependsOn(tasks.assemble)
}

jmh {
    warmupIterations.set(10)
    iterations.set(10)
    fork.set(1)
    timeUnit.set("us")
    resultFormat.set("TEXT")
    resultsFile.set(project.file("${project.rootDir}/jmh-raw.txt"))
}

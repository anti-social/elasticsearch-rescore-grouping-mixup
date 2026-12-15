plugins {
    java
    idea
    id("elasticsearch.esplugin")
    id("nebula.ospackage")
}

configure<org.elasticsearch.gradle.plugin.PluginPropertiesExtension> {
    name = "rescore-grouping-mixup"
    description = "Adds rescorer for mixing up search hits inside their groups."
    classname = "company.evo.elasticsearch.plugin.GroupingMixupPlugin"
    extendedPlugins = listOf("lang-painless")
}

extraConfiguration()

version = Versions.project

dependencies {
    compileOnly("org.elasticsearch.plugin:elasticsearch-scripting-painless-spi:${Versions.elasticsearch}")
}

// ---------------------------------------------------------------------------
// JMH micro-benchmarks: ./gradlew jmh [-Pjmh.include=<regex>] [-Pjmh.args="..."] [-Pjmh.results=<file.json>]
// They are not part of `check`, `assemble` or the plugin bundle.
// ---------------------------------------------------------------------------
val jmhVersion = "1.37"

val jmhSourceSet = sourceSets.create("jmh") {
    // test output brings GroupingMixupRescorerLegacy, the reference implementation
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output +
        configurations.testCompileClasspath.get()
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output +
        configurations.testRuntimeClasspath.get()
}

dependencies {
    "jmhImplementation"("org.openjdk.jmh:jmh-core:$jmhVersion")
    "jmhAnnotationProcessor"("org.openjdk.jmh:jmh-generator-annprocess:$jmhVersion")
}

// Elasticsearch build-tools add `-proc:none` to every javac task, which disables the JMH generator
tasks.named<JavaCompile>("compileJmhJava") {
    doFirst {
        options.compilerArgs.removeAll { it == "-proc:none" }
    }
}

// Elasticsearch precommit checks are meant for production code, not for benchmarks
tasks.matching { it.name.endsWith("Jmh") && it.name != "compileJmh" }.configureEach {
    if (name.startsWith("forbiddenApis") || name.startsWith("checkstyle") || name.startsWith("spotless")) {
        enabled = false
    }
}

tasks.register<JavaExec>("jmh") {
    group = "benchmark"
    description = "Runs JMH benchmarks"
    dependsOn(tasks.named("jmhClasses"))
    classpath = jmhSourceSet.runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    val include = (project.findProperty("jmh.include") as String?) ?: ".*"
    val extra = (project.findProperty("jmh.args") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
    val results = (project.findProperty("jmh.results") as String?)
        ?: layout.buildDirectory.file("jmh-result.json").get().asFile.path
    args = listOf(include, "-rf", "json", "-rff", results) + extra
}

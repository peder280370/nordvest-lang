import java.util.concurrent.atomic.AtomicInteger

dependencies {
    testImplementation(project(":compiler"))
    testImplementation(project(":tools"))
    testImplementation(libs.junit.jupiter.api)
}

// The JUnit classes are one flat folder, tests/unit, beside the other kinds of test.
kotlin.sourceSets["test"].kotlin.setSrcDirs(listOf("unit"))

tasks.test {
    // The project root, so that tests find stdlib/, examples/, docs/status.md and tools/build/libs/nv.jar
    // whatever directory Gradle runs them in.
    systemProperty("projectDir", rootProject.projectDir.absolutePath)
    jvmArgs("-Xmx1g")
    // Test classes are spread over several JVMs. Within one JVM tests still run one at a time,
    // so nothing in the compiler has to be thread-safe; what the JVMs share is the file system
    // (the runtime cache, which Toolchain builds privately and renames into place, and /tmp).
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)

    // Progress: one line as each test class finishes, "[ 412/987] ParserTest: 38 tests".
    // The total is what the last full run counted, so it is missing on the first run
    // and when --tests selects a part.
    val countFile = layout.buildDirectory.file("test-count.txt").get().asFile
    val partial = gradle.startParameter.taskRequests.any { "--tests" in it.args }
    val known = if (!partial && countFile.exists()) countFile.readText().trim().toIntOrNull() else null
    val done = AtomicInteger()
    val failed = AtomicInteger()
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {}
        override fun beforeTest(testDescriptor: TestDescriptor) {}
        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
            done.incrementAndGet()
            if (result.resultType == TestResult.ResultType.FAILURE) failed.incrementAndGet()
        }
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.className != null) {
                val total = known?.toString() ?: "?"
                val at = done.get().toString().padStart(total.length.coerceAtLeast(4))
                val bad = if (failed.get() > 0) ", ${failed.get()} failed so far" else ""
                logger.lifecycle("[$at/$total] ${suite.className!!.substringAfterLast('.')}: ${result.testCount} tests$bad")
            } else if (suite.parent == null && !partial) {
                countFile.parentFile.mkdirs()
                countFile.writeText(done.get().toString())
            }
        }
    })
}

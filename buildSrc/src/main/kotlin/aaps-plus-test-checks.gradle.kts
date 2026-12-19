// JUnit Jupiter only warns about a @Test method it cannot run, such as one whose expression body
// returns a value, and skips it while the task stays green.
tasks.withType<Test>().configureEach {
    systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
}

// Some tests read files under src/ that are not on their classpath (fixtures, a manifest, sources).
// They are inputs too, so the build cache restores a test result only when none of them changed.
tasks.withType<AbstractTestTask>().configureEach {
    inputs.files(layout.projectDirectory.dir("src"))
        .withPropertyName("projectSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

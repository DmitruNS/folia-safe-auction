plugins {
    alias(libs.plugins.shadow)
}

dependencies {
    implementation(project(":core"))
    compileOnly(libs.folia.api)
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") { expand("version" to project.version) }
}

val relocationRoot = "dev.vorosilov.foliasafeauction.libs"

tasks.shadowJar {
    archiveClassifier = ""
    // Service files of the relocated driver must be merged, not dropped as duplicates.
    mergeServiceFiles()
    filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
    relocate("com.zaxxer.hikari", "$relocationRoot.hikari")
    relocate("org.mariadb", "$relocationRoot.mariadb")
    relocate("org.yaml.snakeyaml", "$relocationRoot.snakeyaml")
    // slf4j is provided by the server; do not ship a second copy.
    exclude("org/slf4j/**", "META-INF/maven/**", "META-INF/versions/*/module-info.class", "module-info.class")
}

base.archivesName = "folia-safe-auction"
tasks.jar { archiveClassifier = "plain" }
tasks.assemble { dependsOn(tasks.shadowJar) }

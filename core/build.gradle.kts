// Pure Java: no Bukkit/Folia API on this classpath. All money and item logic lives here.
dependencies {
    api(libs.hikari)
    api(libs.mariadb.jdbc)
    api(libs.snakeyaml)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.testcontainers.mariadb)
}

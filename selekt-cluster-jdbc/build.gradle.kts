/*
 * Copyright 2026 Bloomberg Finance L.P.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

description = "Experimental JDBC facade for embedded Selekt cluster nodes."

plugins {
    kotlin("jvm")
    id("com.android.lint")
    alias(libs.plugins.kover)
    alias(libs.plugins.detekt)
}

repositories {
    mavenCentral()
    google()
}

disableKotlinCompilerAssertions()

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(11))
    }
    withJavadocJar()
    withSourcesJar()
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
}

sourceSets {
    create("integrationTest") {
        compileClasspath += sourceSets.main.get().output
        runtimeClasspath += sourceSets.main.get().output
    }
}

val integrationTestImplementation = configurations.getByName("integrationTestImplementation").apply {
    extendsFrom(configurations.testImplementation.get())
}
val integrationTestRuntimeOnly = configurations.getByName("integrationTestRuntimeOnly").apply {
    extendsFrom(configurations.testRuntimeOnly.get())
}

dependencies {
    api(projects.selektCluster)
    api(projects.selektJdbc)
    implementation(projects.selektApi)
    runtimeOnly(projects.selektSqlite3Sqlcipher)
    testImplementation(projects.selektSqlite3Api)
    testImplementation(projects.selektSqlite3Classes)
    testImplementation(libs.jazzer.junit)
    add(integrationTestImplementation.name, platform(libs.ratis.bom))
    add(integrationTestImplementation.name, libs.ratis.server)
    add(integrationTestRuntimeOnly.name, libs.slf4j.simple)
}

val jvmFuzzProfile = providers.gradleProperty("selekt.fuzz.profile").getOrElse("smoke")
val jvmFuzzDuration = when (jvmFuzzProfile) {
    "smoke" -> "5s"
    "release" -> "1m"
    "scheduled" -> "5m"
    else -> error("Unsupported JVM fuzzing profile: $jvmFuzzProfile")
}
val jvmFuzzTargets = mapOf(
    "jvmFuzzStatementBoundary" to
        "com.bloomberg.selekt.cluster.jdbc.ClusterStatementBoundaryFuzzTest.fuzzStatementBoundary",
    "jvmFuzzApplyCoordinator" to
        "com.bloomberg.selekt.cluster.jdbc.ClusterApplyCoordinatorFuzzTest.fuzzApplyCoordinator"
)
val jvmFuzzTasks = jvmFuzzTargets.map { (taskName, testName) ->
    tasks.register<Test>(taskName) {
        description = "Runs the $testName Jazzer campaign."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        environment("JAZZER_FUZZ", "1")
        filter { includeTestsMatching(testName) }
        systemProperty("jazzer.instrument", "com.bloomberg.selekt.cluster.jdbc.**")
        systemProperty("jazzer.max_duration", jvmFuzzDuration)
        systemProperty("jazzer.reproducer_path", layout.buildDirectory.get().asFile.absolutePath)
        systemProperty("junit.jupiter.execution.parallel.enabled", false)
        systemProperty("junit.jupiter.execution.timeout.mode", "disabled")
        maxHeapSize = "1g"
        outputs.upToDateWhen { false }
        workingDir(layout.buildDirectory.get().asFile)
    }
}
jvmFuzzTasks.zipWithNext().forEach { (previous, next) -> next.configure { mustRunAfter(previous) } }

tasks.register("jvmFuzz") {
    description = "Runs cluster JDBC fuzzing; configure with -Pselekt.fuzz.profile=smoke|release|scheduled."
    group = "verification"
    dependsOn(jvmFuzzTasks)
}

kover {
    currentProject {
        instrumentation {
            disabledForTestTasks.addAll(jvmFuzzTargets.keys + listOf("integrationTest", "jepsenTest"))
        }
    }
    reports {
        filters {
            excludes {
                classes("*Test*", "*\$Companion")
            }
        }
        verify {
            rule("Full unit test coverage") {
                bound {
                    minValue = 100
                }
            }
        }
    }
}

tasks.named("check") {
    dependsOn("koverVerify")
}

tasks.register<Test>("integrationTest") {
    description = "Runs multi-node JDBC cluster integration tests."
    group = "verification"
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    shouldRunAfter("test")
}

val jepsenProfile = providers.gradleProperty("selekt.jepsen.profile").getOrElse("smoke")
require(jepsenProfile in setOf("smoke", "stress")) { "Unsupported Jepsen profile: $jepsenProfile" }
val jepsenSeed = providers.gradleProperty("selekt.jepsen.seed").getOrElse("0")

tasks.register<Test>("jepsenTest") {
    description = "Checks concurrent JDBC histories under partitions, process kills, restarts and snapshot recovery."
    group = "verification"
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    filter { includeTestsMatching("com.bloomberg.selekt.cluster.jdbc.Jepsen*Test") }
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    shouldRunAfter("test")
}

tasks.withType<Test>().matching { it.name in setOf("integrationTest", "jepsenTest") }.configureEach {
    val childRuntimeClasspath = sourceSets["integrationTest"].runtimeClasspath
    doFirst {
        systemProperty("selekt.jepsen.classpath", childRuntimeClasspath.asPath)
    }
    systemProperty("selekt.jepsen.artifacts", layout.buildDirectory.dir("reports/jepsen").get().asFile.absolutePath)
    systemProperty("selekt.jepsen.profile", jepsenProfile)
    systemProperty("selekt.jepsen.seed", jepsenSeed)
    systemProperty("junit.jupiter.execution.parallel.enabled", false)
}

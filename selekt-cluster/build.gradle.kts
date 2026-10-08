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

description = "Experimental embedded Raft replication for Selekt JDBC."

plugins {
    kotlin("jvm")
    id("com.android.lint")
    alias(libs.plugins.kover)
    alias(libs.plugins.protobuf)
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

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
    }
}

dependencies {
    implementation(projects.selektSqlite3Api)
    implementation(projects.selektSqlite3Classes)
    runtimeOnly(projects.selektSqlite3Sqlcipher)
    implementation(libs.protobuf.java)
    implementation(platform(libs.ratis.bom))
    implementation(libs.ratis.client)
    implementation(libs.ratis.grpc)
    implementation(libs.ratis.server)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.ratis.metrics.default)
    testImplementation(libs.jazzer.junit)
}

val jvmFuzzProfile = providers.gradleProperty("selekt.fuzz.profile").getOrElse("smoke")
val jvmFuzzDuration = when (jvmFuzzProfile) {
    "smoke" -> "5s"
    "release" -> "1m"
    "scheduled" -> "5m"
    else -> error("Unsupported JVM fuzzing profile: $jvmFuzzProfile")
}
val jvmFuzzTargets = mapOf(
    "jvmFuzzChangesetStateStore" to
        "com.bloomberg.selekt.cluster.internal.SqliteChangesetStateStoreFuzzTest.fuzzChangesetStateStore",
    "jvmFuzzReplicatedOperation" to
        "com.bloomberg.selekt.cluster.internal.ReplicatedOperationFuzzTest.fuzzReplicatedOperation",
    "jvmFuzzWorkClaimStateMachine" to
        "com.bloomberg.selekt.cluster.internal.WorkClaimStateMachineFuzzTest.fuzzWorkClaimStateMachine",
    "jvmFuzzSnapshotMutation" to
        "com.bloomberg.selekt.cluster.internal.SnapshotMutationFuzzTest.fuzzSnapshotMutation",
    "jvmFuzzRpcAuthorizer" to
        "com.bloomberg.selekt.cluster.internal.ClusterRpcAuthorizerFuzzTest.fuzzRpcAuthorizer"
)
val jvmFuzzTasks = jvmFuzzTargets.map { (taskName, testName) ->
    tasks.register<Test>(taskName) {
        description = "Runs the $testName Jazzer campaign."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        environment("JAZZER_FUZZ", "1")
        filter { includeTestsMatching(testName) }
        systemProperty("jazzer.instrument", "com.bloomberg.selekt.cluster.**")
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

val liveClusterFuzzTask = tasks.register<Test>("jvmFuzzLiveCluster") {
    description = "Runs the stateful live-cluster Jazzer campaign."
    group = "verification"
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    environment("JAZZER_FUZZ", "1")
    filter { includeTestsMatching("com.bloomberg.selekt.cluster.LiveClusterFuzzTest.fuzzLiveCluster") }
    systemProperty("jazzer.instrument", "com.bloomberg.selekt.cluster.**")
    systemProperty("jazzer.max_duration", jvmFuzzDuration)
    systemProperty("jazzer.reproducer_path", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("junit.jupiter.execution.parallel.enabled", false)
    systemProperty("junit.jupiter.execution.timeout.mode", "disabled")
    maxHeapSize = "1g"
    outputs.upToDateWhen { false }
    workingDir(layout.buildDirectory.get().asFile)
    mustRunAfter(jvmFuzzTasks)
}

tasks.register("jvmFuzz") {
    description = "Runs cluster JVM fuzzing; configure with -Pselekt.fuzz.profile=smoke|release|scheduled."
    group = "verification"
    dependsOn(jvmFuzzTasks + liveClusterFuzzTask)
}

kover {
    currentProject {
        instrumentation {
            disabledForTestTasks.addAll(jvmFuzzTargets.keys + "jvmFuzzLiveCluster" + "integrationTest")
        }
    }
}

tasks.register<Test>("integrationTest") {
    description = "Runs multi-node cluster integration tests."
    group = "verification"
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    shouldRunAfter("test")
}

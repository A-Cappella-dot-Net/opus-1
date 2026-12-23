// The node plugin brings Jackson 2.14.2, which has known vulnerabilities. Drop this once a plugin release does not.
buildscript {
    dependencies {
        classpath(platform("com.fasterxml.jackson:jackson-bom:2.18.13"))
    }
}

plugins {
    id("buildlogic.java-library-conventions")
    id("com.github.node-gradle.node") version "7.0.2"
}

val sbeOutputDir = layout.buildDirectory.dir("generated-sources")

sourceSets["main"].java.srcDir(sbeOutputDir)

val generateSbeSources by tasks.registering(JavaExec::class) {
    group = "code generation"
    description = "Generates Java sources from SBE schema"

    classpath = configurations.runtimeClasspath.get()
    mainClass.set("uk.co.real_logic.sbe.SbeTool")
    jvmArgs = listOf(
        "-Dsbe.output.dir=${sbeOutputDir.get()}",
        "-Dsbe.xinclude.aware=true",
        "-Dsbe.java.generate.interfaces=true"
    )
    args = listOf(
        "$projectDir/src/main/resources/sbe/schema.xml"
    )

    outputs.upToDateWhen { false }
}

tasks.compileJava {
    dependsOn(generateSbeSources)
}

val mockitoAgent = configurations.create("mockitoAgent")

dependencies {
    api(project(":madrigal-aeron")) {
        exclude(group = "org.slf4j", module = "slf4j-log4j12")
        exclude(group = "org.apache.logging.log4j", module = "log4j-core")
    }

    implementation(libs.slf4j)
    implementation(libs.log4j) // why exclude and then include back???

    implementation(libs.guava)

    implementation(libs.trove)

    implementation(libs.apache.text)
    implementation(libs.java.websocket)
    implementation(libs.gson)
    implementation(libs.jetty.server)
    implementation(libs.jetty.server.websocket)
    implementation(libs.sbe)

    implementation(libs.spring.framework)

    testImplementation(platform(libs.cucumber.bom))
    testImplementation("io.cucumber:cucumber-java")
    testImplementation("io.cucumber:cucumber-junit-platform-engine")

    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.platform:junit-platform-suite-engine")
    testImplementation("org.junit.jupiter:junit-jupiter")

    testImplementation(libs.mockito)
    mockitoAgent(libs.mockito) { isTransitive = false }
}

tasks {
    test {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = true // To see Cucumber output
        }
        jvmArgs("-javaagent:${mockitoAgent.asPath}")
        jvmArgs("-Xshare:off")
    }
}

// ============================================================
// React Build Configuration
// ============================================================

node {
    download = true
    version = "24.20.0" // LTS; required by Vite 8/vitest 5 (frontend/package.json), which need Node >=20.19/22.12
    npmVersion = "10.2.4"
    workDir = file("${project.projectDir}/.gradle/nodejs")
    npmWorkDir = file("${project.projectDir}/.gradle/npm")
    nodeProjectDir = file("${project.projectDir}/frontend")
}

// The plugin automatically creates these tasks:
// - npmInstall (don't create it!)
// - npm_run_build (for "npm run build")

// Task: Build React application using the plugin's npm_run_build
val buildReact by tasks.registering(com.github.gradle.node.npm.task.NpmTask::class) {
    description = "Build React production bundle"
    group = "react"

    // Plugin's npmInstall is automatically a dependency
    dependsOn(tasks.named("npmInstall"))

    workingDir = file("${project.projectDir}/frontend")
    args = listOf("run", "build")

    inputs.dir("${project.projectDir}/frontend/src")
    inputs.dir("${project.projectDir}/frontend/public")
    inputs.file("${project.projectDir}/frontend/package.json")
    inputs.file("${project.projectDir}/frontend/package-lock.json")
    outputs.dir("${project.projectDir}/frontend/build")
}

// Task: Copy React build to resources
val copyReactBuild by tasks.registering(Copy::class) {
    description = "Copy React build to src/main/resources/static"
    group = "react"

    dependsOn(buildReact)
    from("${project.projectDir}/frontend/build")
    into("${project.projectDir}/src/main/resources/static")
}

// Task: Clean React build artifacts
val cleanReact by tasks.registering(Delete::class) {
    description = "Clean React build artifacts"
    group = "react"

    delete("${project.projectDir}/frontend/build")
    delete("${project.projectDir}/frontend/node_modules")
    delete("${project.projectDir}/src/main/resources/static")
}

// ============================================================
// Integrate React build with Java build process
// ============================================================

// Automatically build React when processing resources
tasks.processResources {
    dependsOn(copyReactBuild)
}

tasks.named("sourcesJar") {
    dependsOn(copyReactBuild)
}

// Clean React when cleaning Java
tasks.clean {
    dependsOn(cleanReact)
}

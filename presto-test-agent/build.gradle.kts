// The shadow plugin brings plexus-utils 4.0.2 and Log4j 2.24.1, which have known vulnerabilities. Drop this once a plugin release does not.
buildscript {
    dependencies {
        constraints {
            classpath("org.codehaus.plexus:plexus-utils:4.0.3")
            classpath("org.apache.logging.log4j:log4j-core:2.25.5")
            classpath("org.apache.logging.log4j:log4j-api:2.25.5")
        }
    }
}

plugins {
    id("buildlogic.java-library-conventions")
    id("com.gradleup.shadow") version "8.3.5"
}

dependencies {
    compileOnly(project(":presto-test-agent-rt"))
    compileOnly(libs.byte.buddy)
    compileOnly(libs.byte.buddy.agent)
}

tasks.shadowJar {
    configurations = listOf(project.configurations.compileClasspath.get())
    archiveClassifier.set("agent")
    mergeServiceFiles()
    relocate("net.bytebuddy", "net.a_cappella.presto.testagent.shaded.bytebuddy")

    dependencies {
        exclude(project(":presto-test-agent-rt"))
    }

    manifest {
        attributes(
            "Premain-Class"            to "net.a_cappella.presto.testagent.ProxyAgent",
            "Agent-Class"              to "net.a_cappella.presto.testagent.ProxyAgent",
            "Can-Redefine-Classes"     to "true",
            "Can-Retransform-Classes"  to "true"
        )
    }
}

// Make `build` produce the shaded jar and nothing else.
tasks.assemble {
    dependsOn(tasks.shadowJar)
}
import dev.detekt.gradle.Detekt

plugins {
    id("dev.detekt")
}

detekt {
    config.setFrom("${project.rootDir}/detekt.yml")
}

tasks.withType<Detekt>().configureEach {
    reports {
        val detektDir = layout.buildDirectory.dir("reports/detekt")

        markdown.required.set(true)
        markdown.outputLocation.set(detektDir.map { it.file("detekt.md") })

        html.required.set(true)
        html.outputLocation.set(detektDir.map { it.file("detekt.html") })

        checkstyle.required.set(false)
        sarif.required.set(false)
    }
}

tasks.register("detektAll") {
    allprojects {
        this@register.dependsOn(tasks.withType<Detekt>())
    }
}

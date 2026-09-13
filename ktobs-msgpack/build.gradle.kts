plugins {
    id("ktobs.common")
    id("ktobs.multiplatform")
    id("ktobs.publish")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.serialization.json)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

mavenPublishing {
    pom {
        name = "ktobs-msgpack"
        description = "MsgPack codec for kotlinx JsonElement trees"
    }
}

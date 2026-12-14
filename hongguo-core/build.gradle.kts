plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

sourceSets {
    main {
        kotlin.srcDir("../hongguo-upstream/kotlin-tv/core/src/main/kotlin")
        resources.srcDir("../hongguo-upstream/kotlin-tv/core/src/main/resources")
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.0.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation("org.json:json:20240303")
    implementation("org.jsoup:jsoup:1.17.2")
}

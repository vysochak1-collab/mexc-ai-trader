import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

// JVM-стенд для перевірки порту Q2* (Q2Engine.kt, Q2Glue.kt) разом із РЕАЛЬНИМИ класами застосунку — без Android SDK.
// Потрібні: Gradle 8.x і JDK 17 або новіший; перший запуск завантажує плагін Kotlin, org.json і JUnit з Інтернету.
// Запуск:  gradle test                       (проєкт лежить у корені застосунку, поруч із app/)
//          gradle test -PappSrc=/шлях/до/app/src/main/java
plugins {
    kotlin("jvm") version "2.0.21"
}
repositories { mavenCentral() }
dependencies {
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
kotlin {
    compilerOptions {
        // Реальний застосунок збирається Kotlin 1.9.25 (фронтенд K1): перевіряємо за тими самими правилами мови й API, а не за 2.0
        languageVersion.set(KotlinVersion.KOTLIN_1_9)
        apiVersion.set(KotlinVersion.KOTLIN_1_9)
    }
}

// Джерела застосунку беремо як є (без копіювання): за замовчуванням ../app/src/main/java, або -PappSrc=...
val appSrc: String = (findProperty("appSrc") as String?) ?: file("../app/src/main/java").path
require(file(appSrc).isDirectory) {
    "Не знайдено джерел застосунку: $appSrc. Покладіть проєкт у корінь застосунку (поруч із app/) або вкажіть -PappSrc=/шлях/до/app/src/main/java"
}
sourceSets {
    main {
        kotlin.srcDir(appSrc)
        // Android-залежні частини застосунку (сервіси, активність, WebSocket) у стенд не входять; їх замінює мала заглушка AppRuntime
        kotlin.exclude(
            "**/MonitorService.kt", "**/MainActivity.kt", "**/FloatingSignalService.kt", "**/BootReceiver.kt",
            "**/GitHubUpdater.kt", "**/PcBridgeServer.kt", "**/AppRuntime.kt", "**/MexcWebSocketClient.kt", "**/ChartLiveStream.kt"
        )
    }
}
tasks.test {
    useJUnit()
    jvmArgs("-Xmx2g")
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

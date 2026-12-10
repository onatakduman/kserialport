plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.maven.publish)
}

android {
    namespace = "com.onatakduman.kserialport"
    compileSdk = 36

    defaultConfig {
        minSdk = 26

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                cppFlags("")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        jniLibs {
            // Ship the .so files with their symbols. The consuming app strips
            // them before packaging its APKs (no size cost for users), and with
            // ndk.debugSymbolLevel set it uploads the symbols to Play, so
            // native crashes and ANRs in libkserialport.so are symbolicated.
            keepDebugSymbols += "**/libkserialport.so"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
}

// Vanniktech Maven Publish configuration
mavenPublishing {
    publishToMavenCentral(com.vanniktech.maven.publish.SonatypeHost.CENTRAL_PORTAL)

    // Only sign publications when not on JitPack (JitPack doesn't have GPG keys)
    if (System.getenv("JITPACK") == null) {
        signAllPublications()
    }

    coordinates(
        project.findProperty("GROUP").toString(),
        "kserialport",
        project.findProperty("VERSION_NAME").toString()
    )

    pom {
        name.set("KSerialPort")
        description.set("A modern, thread-safe, and reactive Android Serial Port library written in Kotlin")
        url.set("https://github.com/onatakduman/android-k-serialport")
        inceptionYear.set("2024")

        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }

        developers {
            developer {
                id.set("onatakduman")
                name.set("Onat Akduman")
                email.set("onatakduman@gmail.com")
            }
        }

        scm {
            connection.set("scm:git:git://github.com/onatakduman/android-k-serialport.git")
            developerConnection.set("scm:git:ssh://github.com:onatakduman/android-k-serialport.git")
            url.set("https://github.com/onatakduman/android-k-serialport")
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.timber)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
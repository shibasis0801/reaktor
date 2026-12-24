import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

// A PDF reader for every Android version, with passwords and word positions, on PdfBox-Android.
//
// Split out of :reaktor-pdf because depending on it is not free: PdfBox-Android adds a few
// megabytes of classes, character maps and fonts to the app that links it. Android's own reader,
// in :reaktor-pdf, costs nothing but starts at Android 15 and gives no positions. An app that
// reads tables out of PDFs on the phones people have depends on this module and installs
// `PdfBoxAndroidReader` in `Feature.Pdf`.
//
// No permission, no network: PdfBox-Android's manifest declares none.
//
// Each of the three BouncyCastle jars below carries the same META-INF/LICENSE.md, so an app that
// links this module keeps one: `packaging { resources { pickFirsts += "META-INF/LICENSE.md" } }`.
library(namespace = "dev.shibasis.reaktor.pdf.box", targets = Targets.Android) {
    dependencies {
        common {
            api(projects.reaktorPdf)
        }
        android {
            // Apache 2.0.
            implementation("com.tom-roush:pdfbox-android:2.0.27.0") {
                // PdfBox-Android asks for BouncyCastle's builds named for Java 1.5 to 1.8, and
                // :reaktor-crypto for the ones named for 1.8 and up: the same classes under two
                // names, which Gradle can't see as one library and an APK refuses to package twice.
                // The jdk18on builds serve Java 8 and later, so PdfBox-Android gets those instead.
                exclude(group = "org.bouncycastle")
            }
            // The three PdfBox-Android asks for, at the version :reaktor-crypto uses. MIT-style licence.
            implementation("org.bouncycastle:bcprov-jdk18on:1.86")
            implementation("org.bouncycastle:bcpkix-jdk18on:1.86")
            implementation("org.bouncycastle:bcutil-jdk18on:1.86")
        }
    }
}

extensions.configure<com.android.build.api.dsl.LibraryExtension> {
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}

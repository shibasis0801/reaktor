import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.devtools", targets = Targets.All) {
    dependencies {
        common {
            api(Reaktor.Service, Reaktor.Work, Reaktor.Performance, Reaktor.GraphPort)
            implementation(Reaktor.Crypto, Reaktor.Rffi)
            commonCoroutines()
        }
        android {
            implementation(Versions.Kotlin.KtorNetwork)
        }
        apple { implementation(Versions.Kotlin.KtorNetwork) }
        jvm {
            implementation(Versions.Kotlin.KtorNetwork)
            implementation(Versions.Kotlin.KtorWebSockets)
        }
    }
    sources("src/socketMain/kotlin", targets = Targets.Android + Targets.Apple + Targets.Jvm)
    sources("src/jvmSharedMain/kotlin", targets = Targets.Android + Targets.Jvm)
}

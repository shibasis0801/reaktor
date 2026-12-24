import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.android.activityFragment
import dev.shibasis.dependeasy.android.androidCoroutines
import dev.shibasis.dependeasy.android.extensions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Compose
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.web.pnpm.kotlinWrappers
import dev.shibasis.dependeasy.web.pnpm.react
import dev.shibasis.dependeasy.web.pnpm.webCoroutines

plugins { id("dev.shibasis.dependeasy.compose-library") }

library(namespace = "dev.shibasis.reaktor.ui", targets = Targets.All, ui = Compose(resources = "dev.shibasis.reaktor.ui.generated.resources")) {
    dependencies {
        common {
            api(Reaktor.Core, Reaktor.Io, Reaktor.SurfaceCompose, Reaktor.Graph)
            api(Versions.Compose.Runtime)
            implementation(Versions.Compose.Resources)
            api(Versions.Compose.Foundation)
            api(Versions.Compose.Material3)
            api(Versions.Compose.BackHandler)
        }
        commonTest { implementation(Versions.Compose.UiTest) }
        web {
            kotlinWrappers()
            react()
            webCoroutines()
        }
        android {
            activityFragment()
            androidCoroutines()
            extensions()
        }
        apple { api(Versions.Kotlin.AtomicFu) }
        jvm { api(Versions.Compose.Desktop) }
        jvmTest { implementation(Reaktor.Performance) }
    }
}


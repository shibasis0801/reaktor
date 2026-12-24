package dev.shibasis.reaktor.compiler.plugin.prototype

import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal object PrototypeIds {
    val COMPOSABLE_FQ_NAME = FqName("androidx.compose.runtime.Composable")
    val MODIFIER_FQ_NAME = FqName("androidx.compose.ui.Modifier")
    val MODIFIER_CLASS_ID = ClassId(FqName("androidx.compose.ui"), Name.identifier("Modifier"))

    val SURFACE_COMPOSE_PKG = FqName("dev.shibasis.reaktor.surface.compose")
    val PROTOTYPE_COMPOSE_PKG = FqName("dev.shibasis.reaktor.surface.compose.prototype")
    val SURFACE_TARGET_PKG = FqName("dev.shibasis.reaktor.surface.target")

    val LIVE_LITERAL_STORE_CLASS_ID = ClassId(PROTOTYPE_COMPOSE_PKG, Name.identifier("LiveLiteralStore"))
    val LIVE_RELOAD_KEY_REGISTRY_CLASS_ID = ClassId(PROTOTYPE_COMPOSE_PKG, Name.identifier("LiveReloadKeyRegistry"))
    val LIVE_RELOAD_ENTER_GROUP_ID = CallableId(LIVE_RELOAD_KEY_REGISTRY_CLASS_ID, Name.identifier("enterGroup"))
    val SOURCE_ANCHOR_CLASS_ID = ClassId(SURFACE_TARGET_PKG, Name.identifier("SourceAnchor"))
    val SOURCE_ANCHOR_EXT_ID = CallableId(SURFACE_COMPOSE_PKG, Name.identifier("sourceAnchor"))

    fun liveLiteralCallable(methodName: String): CallableId =
        CallableId(LIVE_LITERAL_STORE_CLASS_ID, Name.identifier(methodName))
}

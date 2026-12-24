package dev.shibasis.reaktor.surface

interface ThemeSnapshot {
    val id: String
    val motion: SurfaceMotion get() = SurfaceMotion.Default
    val schema: SurfaceSchema get() = SurfaceSchema.Default
}

fun ThemeSnapshot.toCssVariables(prefix: String = "--surface"): Map<String, String> =
    schema.toCssVariables(prefix)

class ThemeMismatch(val expected: String, val actual: String) :
    IllegalStateException("A $expected appearance was drawn under the theme '$actual'")

fun interface ComponentRecipe<P : Any, S : Any, V : Any> {
    fun resolve(properties: P, state: S, theme: ThemeSnapshot): V
}

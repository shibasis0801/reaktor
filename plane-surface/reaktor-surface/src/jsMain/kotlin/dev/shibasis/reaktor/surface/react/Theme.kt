package dev.shibasis.reaktor.surface.react

import dev.shibasis.reaktor.surface.*
import react.*

private object BareReactTheme : ThemeSnapshot { override val id = "bare" }
/** Browser styles stay in the DOM adapter; recipes still consume the common theme snapshot. */
class ReactAppearanceKey<A : Any>(val name: String, val default: A)
class ReactAppearances(private val entries: Map<ReactAppearanceKey<*>, Any> = emptyMap(),
    private val controls: Map<String, ReactAppearance> = emptyMap()) {
    @Suppress("UNCHECKED_CAST") operator fun <A : Any> get(key: ReactAppearanceKey<A>): A = entries[key] as A? ?: key.default
    fun <A : Any> with(key: ReactAppearanceKey<A>, value: A) = ReactAppearances(entries + (key to value), controls)
    fun with(component: ReactSurface, appearance: ReactAppearance) = ReactAppearances(entries, controls + (component.name to appearance))
    internal fun control(name: String): ReactAppearance? = controls[name]
}
enum class ReactSurface {
    Action, Panel, Field, Form, Dialog, Tabs, Checkbox, Switch, Select, RadioGroup, ToggleGroup,
    Disclosure, Collection, Menu, Tooltip, Splitter, ToastHost, Progress, Separator, Badge, Text, Icon, StateView,
    DataTable, DocumentTabs, Popover, Sheet, Bar, Section, Property, Metric, Finding, ListRow, ActionGroup,
    ContactPlate, MovingFace, Tag, Sparkline, Bars, RangeBar,
}
class ReactAppearanceSlot(val properties: dynamic, val theme: ThemeSnapshot, val content: ReactNode)
fun interface ReactAppearance { fun render(slot: ReactAppearanceSlot): ReactNode }
private fun tagSurfaceElement(name: String, props: dynamic, rendered: dynamic, generatedId: String): dynamic {
    if (rendered == null || jsTypeOf(rendered) != "object" || rendered.type == null) return rendered
    // Only clone intrinsic HTML elements (string tag types) to avoid breaking Fragment or custom FC prop contracts.
    if (jsTypeOf(rendered.type) != "string") return rendered
    val kind = name.lowercase()
    val renderedProps = rendered.props
    val explicitId = (props?.id as? String)?.takeIf { it.isNotBlank() }
        ?: (props?.testId as? String)?.takeIf { it.isNotBlank() }
        ?: (if (renderedProps != null) renderedProps["data-surface-id"] as? String else null)?.takeIf { it.isNotBlank() }
        ?: (if (renderedProps != null) renderedProps["data-testid"] as? String else null)?.takeIf { it.isNotBlank() }
        ?: "$kind-$generatedId"
    val extra = js("({})")
    extra["data-surface-kind"] = kind
    extra["data-surface-id"] = explicitId
    val anchor = (props?.sourceAnchor as? String)?.takeIf { it.isNotBlank() }
    if (anchor != null) extra["data-surface-anchor"] = anchor
    val merged = js("Object.assign({}, rendered.props, extra)")
    val key = rendered.key
    if (key != null) merged.key = key
    val ref = rendered.ref
    if (ref != null) merged.ref = ref
    return createElement(rendered.type, merged)
}

internal fun surfaceAppearance(name: String, props: dynamic, content: dynamic): dynamic {
    val environment = useSurfaceEnvironment()
    val autoId = useId().toString().replace(":", "")
    val rendered = environment.appearances.control(name)?.render(
        ReactAppearanceSlot(props, environment.snapshot, content.unsafeCast<ReactNode>()),
    ) ?: content
    return tagSurfaceElement(name, props, rendered, autoId)
}
data class ReactEnvironment(
    val snapshot: ThemeSnapshot = BareReactTheme,
    val appearances: ReactAppearances = ReactAppearances(),
    val keys: KeyConvention = browserKeys(),
    val reducedMotion: Boolean = false,
    val rightToLeft: Boolean = false,
    val onCue: (FeedbackCue) -> Unit = {},
    val cssPrefix: String = "--surface",
)

fun ThemeSnapshot.cssStyle(prefix: String = "--surface"): dynamic {
    val style = js("({})")
    toCssVariables(prefix).forEach { (key, value) -> style[key] = value }
    return style
}

private val themeContext = createContext(ReactEnvironment())
external interface SurfaceThemeProps : PropsWithChildren { var environment: ReactEnvironment }
val SurfaceTheme = FC<SurfaceThemeProps> { props ->
    themeContext.Provider { value = props.environment; +props.children }
}

external interface SurfaceHostProps : PropsWithChildren {
    var environment: ReactEnvironment
    var className: String?
}

private data class SurfaceHostOverrides(
    val scheme: String? = null,
    val rightToLeft: Boolean? = null,
    val reducedMotion: Boolean? = null,
    val textScale: Double? = null,
    val cssVars: Map<String, String> = emptyMap(),
)

private val surfaceLoopbackHosts = setOf("localhost", "127.0.0.1", "[::1]")
private val surfaceCssKey = Regex("^--[A-Za-z0-9_-]{1,96}$")
private val surfaceCssVal = Regex("^[#A-Za-z0-9.,()%\\s/_-]{1,120}$")

private fun canMutateSurfaceHost(): Boolean {
    val loc = js("typeof window !== 'undefined' ? window.location : null") ?: return false
    val proto = loc.protocol as? String ?: return false
    val host = loc.hostname as? String ?: return false
    return proto == "http:" && host in surfaceLoopbackHosts
}

val SurfaceHost = FC<SurfaceHostProps> { props ->
    val (overrides, setOverrides) = useState(SurfaceHostOverrides())
    val baseEnv = props.environment
    val effectiveEnv = useMemo(baseEnv, overrides) {
        baseEnv.copy(
            rightToLeft = overrides.rightToLeft ?: baseEnv.rightToLeft,
            reducedMotion = overrides.reducedMotion ?: baseEnv.reducedMotion,
        )
    }
    val baseVars = useMemo(effectiveEnv.snapshot, effectiveEnv.cssPrefix) {
        effectiveEnv.snapshot.toCssVariables(effectiveEnv.cssPrefix)
    }
    val style = useMemo(baseVars, overrides.cssVars, overrides.textScale) {
        val out = js("({})")
        baseVars.forEach { (key, value) -> out[key] = value }
        overrides.cssVars.forEach { (key, value) -> out[key] = value }
        overrides.textScale?.let { scale -> out["fontSize"] = "${(scale * 100.0).toInt()}%" }
        out
    }
    val hostClass = "surface-host ${props.className.orEmpty()}".trim()
    val scheme = overrides.scheme ?: if (effectiveEnv.snapshot.schema.dark) "dark" else "light"
    val dir = if (effectiveEnv.rightToLeft) "rtl" else "ltr"

    useEffect(effectiveEnv.snapshot.id, scheme, effectiveEnv.cssPrefix, baseVars) {
        val win = js("typeof window !== 'undefined' ? window : null")
        if (win != null) {
            val tokensObj = js("({})")
            baseVars.forEach { (k, v) -> tokensObj[k] = v }
            val api = js("({})")
            api.kind = "surface-dom"
            api.theme = effectiveEnv.snapshot.id
            api.scheme = scheme
            api.cssPrefix = effectiveEnv.cssPrefix
            api.tokens = tokensObj
            api.readOnly = !canMutateSurfaceHost()
            api.applyOverride = { patch: dynamic ->
                if (!canMutateSurfaceHost() || patch == null) {
                    false
                } else {
                    setOverrides { prev ->
                        val nextScheme = (patch.scheme as? String)?.takeIf { it == "dark" || it == "light" } ?: prev.scheme
                        val nextRtl = (patch.rightToLeft as? Boolean) ?: prev.rightToLeft
                        val nextReduced = (patch.reducedMotion as? Boolean) ?: prev.reducedMotion
                        val nextScale = (patch.textScale as? Number)?.toDouble()?.coerceIn(0.75, 2.0) ?: prev.textScale
                        val nextVars = prev.cssVars.toMutableMap()
                        val rawTokens = patch.tokens
                        if (rawTokens != null && jsTypeOf(rawTokens) == "object") {
                            val keys = js("Object.keys(rawTokens)").unsafeCast<Array<String>>()
                            for (rawKey in keys) {
                                val cssKey = if (rawKey.startsWith("--")) rawKey else "${effectiveEnv.cssPrefix}-${rawKey.replace('.', '-')}"
                                val rawVal = rawTokens[rawKey] as? String ?: continue
                                if (surfaceCssKey.matches(cssKey) && surfaceCssVal.matches(rawVal)) {
                                    nextVars[cssKey] = rawVal
                                }
                            }
                        }
                        SurfaceHostOverrides(nextScheme, nextRtl, nextReduced, nextScale, nextVars)
                    }
                    true
                }
            }
            api.resetOverrides = {
                setOverrides(SurfaceHostOverrides())
                true
            }
            win.__reaktorSurface = api
        }
    }

    themeContext.Provider {
        value = effectiveEnv
        +element(
            "div",
            attrs(
                "className" to hostClass,
                "dir" to dir,
                "data-surface-theme" to effectiveEnv.snapshot.id,
                "data-surface-scheme" to scheme,
                "data-surface-reduced-motion" to effectiveEnv.reducedMotion.toString(),
                "style" to style,
            ),
            props.children,
        ).unsafeCast<ReactNode>()
    }
}

fun useSurfaceEnvironment(): ReactEnvironment = useContext(themeContext)
fun <P : Any, S : Any, V : Any> useSurfaceRecipe(recipe: ComponentRecipe<P, S, V>, properties: P, state: S): V =
    recipe.resolve(properties, state, useSurfaceEnvironment().snapshot)

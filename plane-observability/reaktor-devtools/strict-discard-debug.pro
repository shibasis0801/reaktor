# Opt-in strict release verification rules for apps shipping ReleaseSafe DevTools.
# Include this file in release buildTypes to prove R8 stripped all debug-only mutating handlers.
-checkdiscard class dev.shibasis.reaktor.devtools.OverrideStore { *; }
-checkdiscard class dev.shibasis.reaktor.devtools.FaultRule { *; }
-checkdiscard class dev.shibasis.reaktor.devtools.FaultInjector { *; }
-checkdiscard class dev.shibasis.reaktor.devtools.PortWatches { *; }

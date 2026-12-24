package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.telemetry.vitals.processUptime
import dev.shibasis.reaktor.telemetry.vitals.watchLongAnimationFrames
import dev.shibasis.reaktor.telemetry.vitals.watchWebVitals
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

class WebVitalsTest {
    @BeforeTest fun browser() {
        js("""
            globalThis.__saved = { performance: Object.getOwnPropertyDescriptor(globalThis, 'performance') };
            globalThis.__observers = {};
            globalThis.document = { visibilityState: 'visible', listeners: {},
                addEventListener: function(type, listener) { this.listeners[type] = listener; },
                removeEventListener: function(type) { delete this.listeners[type]; } };
            Object.defineProperty(globalThis, 'performance', { configurable: true, writable: true, value: {
                now: function() { return 1234; },
                getEntriesByType: function() { return [{ responseStart: 120 }]; } } });
            globalThis.PerformanceObserver = function(callback) {
                this.callback = callback;
                this.observe = function(options) { globalThis.__observers[options.type] = this; };
                this.disconnect = function() {};
            };
            globalThis.PerformanceObserver.supportedEntryTypes = ['paint', 'largest-contentful-paint', 'event', 'long-animation-frame'];
        """)
    }

    @AfterTest fun node() {
        js("""
            delete globalThis.document;
            delete globalThis.PerformanceObserver;
            delete globalThis.__observers;
            if (globalThis.__saved.performance) Object.defineProperty(globalThis, 'performance', globalThis.__saved.performance);
            delete globalThis.__saved;
        """)
    }

    private fun deliver(type: String, entries: dynamic) {
        val observer: dynamic = js("globalThis.__observers")[type]
        val list: dynamic = js("({})")
        list.getEntries = { entries }
        observer.callback(list)
    }

    @Test fun navigationPaintAndInteractionsReportOnceThePageIsHidden() {
        val vitals = mutableListOf<Pair<String, Double>>()
        val stop = watchWebVitals { name, value -> vitals += name to value.inWholeMicroseconds / 1000.0 }
        deliver("paint", js("[{name: 'first-paint', startTime: 250}, {name: 'first-contentful-paint', startTime: 300}]"))
        deliver("largest-contentful-paint", js("[{startTime: 700}, {startTime: 900}]"))
        deliver("event", js("[{interactionId: 7, duration: 80}, {interactionId: 7, duration: 240}, {interactionId: 9, duration: 120}, {interactionId: 0, duration: 900}]"))
        assertEquals(listOf("ttfb" to 120.0, "fcp" to 300.0), vitals)
        js("globalThis.document.visibilityState = 'hidden'; globalThis.document.listeners['visibilitychange']()")
        assertEquals(listOf("ttfb" to 120.0, "fcp" to 300.0, "lcp" to 900.0, "inp" to 240.0), vitals)
        js("globalThis.document.listeners['visibilitychange']()")
        assertEquals(4, vitals.size)
        stop()
        assertEquals(1234.milliseconds, processUptime())
    }

    @Test fun longAnimationFramesBelowTheThresholdAreIgnored() {
        val frames = mutableListOf<Double>()
        watchLongAnimationFrames(50.milliseconds) { frames += it.inWholeMicroseconds / 1000.0 }
        deliver("long-animation-frame", js("[{duration: 30}, {duration: 120}, {duration: 50}]"))
        assertEquals(listOf(120.0, 50.0), frames)
    }

    @Test fun outsideABrowserNothingIsObserved() {
        node()
        assertNull(processUptime())
        assertEquals(Unit, watchWebVitals { _, _ -> error("no browser") }())
        browser()
    }
}

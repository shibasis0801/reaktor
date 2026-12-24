package dev.shibasis.reaktor.cloudflare

import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlin.js.Promise
import kotlin.test.*

@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
class WorkerJwtVerifierTest {
    private val aud = listOf("fixture-api")

    @Test fun rejectsEmptyAndBlankAudienceListsFailClosed() = GlobalScope.promise {
        val f = fixture()
        try {
            val jwt = token(f, "old")
            val verifier =
                WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/pinned", f.pinned as String)
            assertNull(verifier.verify(jwt, emptyList()))
            assertNull(verifier.verify(jwt, listOf("", "   ")))
            assertNotNull(verifier.verify(jwt, aud))
        } finally { f.restore() }
    }

    @Test fun repeatedVerifiersShareOnePinnedParseAndOneConcurrentKeyImport() = GlobalScope.promise {
        val f = fixture()
        try {
            val jwt = token(f, "old")
            val subjects = coroutineScope {
                (0 until 8).map {
                    async {
                        WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/pinned", f.pinned as String)
                            .verify(jwt, aud)?.subject
                    }
                }.awaitAll()
            }
            assertEquals(List(8) { "reader" }, subjects)
            assertEquals(1, f.parses as Int)
            assertEquals(1, f.imports as Int)
            assertEquals(0, f.reads as Int)
        } finally { f.restore() }
    }

    @Test fun aNewKidRefreshesASingleOldKey() = GlobalScope.promise {
        val f = fixture()
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/new-kid")
            assertEquals("reader", verifier.verify(token(f, "old"), aud)?.subject)
            f.rotate()
            assertEquals("reader", verifier.verify(token(f, "new"), aud)?.subject)
            assertEquals(2, f.reads as Int)
            assertEquals(2, f.imports as Int)
        } finally { f.restore() }
    }

    @Test fun aReusedKidRefreshesAfterAShortAge() = GlobalScope.promise {
        val f = fixture()
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/reused-kid")
            assertNotNull(verifier.verify(token(f, "old"), aud))
            f.rotate(true)
            val rotated = token(f, "old")
            f.age(59_000)
            assertNull(verifier.verify(rotated, aud))
            assertEquals(1, f.reads as Int)
            assertEquals(1, f.imports as Int)
            f.age(1_000)
            assertNotNull(verifier.verify(rotated, aud))
            assertEquals(2, f.reads as Int)
            assertEquals(2, f.imports as Int)
        } finally { f.restore() }
    }

    @Test fun aTokenWithoutAKidRefreshesAfterAShortAge() = GlobalScope.promise {
        val f = fixture()
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/no-kid")
            assertNotNull(verifier.verify(token(f, null), aud))
            f.rotate(); f.age(61000)
            assertNotNull(verifier.verify(token(f, null), aud))
            assertEquals(2, f.reads as Int)
        } finally { f.restore() }
    }

    @Test fun randomKidsThrottleTheNetworkAndCacheWrites() = GlobalScope.promise {
        val f = fixture()
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/throttle")
            assertNotNull(verifier.verify(token(f, "old"), aud))
            val random = (0 until 20).map { token(f, "random$it") }
            val another = token(f, "another")
            f.rotate()
            random.forEach { assertNull(verifier.verify(it, aud)) }
            assertEquals(2, f.reads as Int)
            assertEquals(2, f.puts as Int)
            f.age(31000)
            assertNull(verifier.verify(another, aud))
            assertEquals(3, f.reads as Int)
        } finally { f.restore() }
    }

    @Test fun aColoHitKeepsTheOriginalFetchAge() = GlobalScope.promise {
        val f = fixture()
        try {
            val url = "https://fixture.invalid/cache-age-url"
            assertNotNull(WorkerJwtVerifier("https://fixture.invalid", url).verify(token(f, "old"), aud))
            f.age(3_590_000)
            clearJwksMemoryForTest()
            val verifier = WorkerJwtVerifier("https://fixture.invalid", url)
            assertNotNull(verifier.verify(token(f, "old"), aud))
            assertEquals(1, f.reads as Int)
            f.age(11000)
            assertNotNull(verifier.verify(token(f, "old"), aud))
            assertEquals(2, f.reads as Int)
        } finally { f.restore() }
    }

    @Test fun aKvHitKeepsItsAgeAndRandomKidsCannotRestampIt() = GlobalScope.promise {
        val f = fixture()
        try {
            val kv = KvNamespace(f.kv.unsafeCast<RawKvNamespace>())
            val url = "https://fixture.invalid/kv-age-url"
            assertNotNull(
                WorkerJwtVerifier("https://fixture.invalid", url, kv = kv)
                    .verify(token(f, "old"), aud),
            )
            f.held.clear()
            clearJwksMemoryForTest()
            f.age(3_590_000)
            val verifier = WorkerJwtVerifier("https://fixture.invalid", url, kv = kv)
            assertNotNull(verifier.verify(token(f, "old"), aud))
            assertEquals(1, f.reads as Int)
            assertEquals(1, f.kvPuts as Int)
            f.age(11000)
            assertNotNull(verifier.verify(token(f, "old"), aud))
            assertEquals(2, f.reads as Int)
            f.rotate()
            val random = (0 until 10).map { token(f, "missing$it") }
            random.forEach { assertNull(verifier.verify(it, aud)) }
            assertEquals(2, f.reads as Int)
            assertEquals(2, f.kvPuts as Int)
        } finally { f.restore() }
    }

    @Test fun concurrentRotationRequestsShareOneRefreshAndAllSucceed() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/concurrent-rot")
            assertEquals("reader", verifier.verify(token(f, "old"), aud)?.subject)
            assertEquals(1, f.reads as Int)

            f.rotate()
            val rotatedToken = token(f, "new")
            val delayedFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
                js("new Promise(function(resolve){setTimeout(resolve, 40)})").unsafeCast<Promise<Unit>>()
                    .then { originalFetch(url, init).unsafeCast<Promise<dynamic>>() }
            }
            js("globalThis.fetch = delayedFetch")

            val subjects = coroutineScope {
                (0 until 10).map { async { verifier.verify(rotatedToken, aud)?.subject } }.awaitAll()
            }
            assertEquals(List(10) { "reader" }, subjects)
            assertEquals(2, f.reads as Int)
            assertEquals(2, f.puts as Int)
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun coldStartBurstCoalescesIntoOneFetchAndOneCacheWrite() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        try {
            val kv = KvNamespace(f.kv.unsafeCast<RawKvNamespace>())
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/cold-burst", kv = kv)
            val jwt = token(f, "old")
            val delayedFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
                js("new Promise(function(resolve){setTimeout(resolve, 30)})").unsafeCast<Promise<Unit>>()
                    .then { originalFetch(url, init).unsafeCast<Promise<dynamic>>() }
            }
            js("globalThis.fetch = delayedFetch")

            val subjects = coroutineScope {
                (0 until 20).map { async { verifier.verify(jwt, aud)?.subject } }.awaitAll()
            }
            assertEquals(List(20) { "reader" }, subjects)
            assertEquals(1, f.reads as Int)
            assertEquals(1, f.puts as Int)
            assertEquals(1, f.kvPuts as Int)
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun failedRefreshUsesShortCooldownInsteadOfFullThirtySeconds() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/failed-cooldown")
            assertNotNull(verifier.verify(token(f, "old"), aud))
            f.rotate()
            val rotatedToken = token(f, "new")

            var failUpstream = true
            val flakyFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
                if (failUpstream) {
                    Promise.resolve<dynamic>(js("new Response('down',{status:503})"))
                } else {
                    originalFetch(url, init).unsafeCast<Promise<dynamic>>()
                }
            }
            js("globalThis.fetch = flakyFetch")

            assertNull(verifier.verify(rotatedToken, aud))
            failUpstream = false
            f.age(5_000)
            assertEquals("reader", verifier.verify(rotatedToken, aud)?.subject)
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }
}

internal suspend fun fixture(): dynamic {
    val source = """async function(){
    const original={fetch:globalThis.fetch,caches:globalThis.caches,now:Date.now,parse:JSON.parse,importKey:crypto.subtle.importKey};
    let now=Date.now(), active=0, reads=0, puts=0, kvPuts=0, imports=0, parses=0, reuseKid=false;const kvData=new Map();
    const pairs=await Promise.all([0,1].map(()=>crypto.subtle.generateKey({name:'ECDSA',namedCurve:'P-256'},true,['sign','verify'])));
    const keys=await Promise.all(pairs.map(p=>crypto.subtle.exportKey('jwk',p.publicKey)));
    const held=new Map();
    const jwks=()=>({keys:[Object.assign({},keys[active],{kid:active&&!reuseKid?'new':'old',alg:'ES256'})]});
    const pinned=JSON.stringify(jwks());
    crypto.subtle.importKey=function(...args){imports++;return original.importKey.apply(this,args)};
    JSON.parse=function(text,...args){if(text===pinned)parses++;return original.parse.call(this,text,...args)};
    Date.now=()=>now;
    globalThis.caches={default:{async match(req){return held.get(req.url)?.clone()},async put(req,res){puts++;held.set(req.url,res.clone())}}};
    globalThis.fetch=async()=>{reads++;return Response.json(jwks())};
    const segment=x=>btoa(JSON.stringify(x)).replace(/=/g,'').replace(/\+/g,'-').replace(/\//g,'_');
    return {get reads(){return reads},get puts(){return puts},get kvPuts(){return kvPuts},get imports(){return imports},get parses(){return parses},pinned,
      kv:{async get(k){return kvData.get(k)??null},async put(k,v){kvPuts++;kvData.set(k,v)}},
      held,rotate(sameKid=false){active=1;reuseKid=sameKid},age(ms){now+=ms},
      restore(){Date.now=original.now;globalThis.fetch=original.fetch;globalThis.caches=original.caches;JSON.parse=original.parse;crypto.subtle.importKey=original.importKey},
      async token(kid){
        const header={alg:'ES256'};if(kid!==null)header.kid=kid;
        const input=segment(header)+'.'+segment({iss:'https://fixture.invalid',sub:'reader',aud:'fixture-api',exp:Math.floor(now/1000)+7200});
        const bytes=new Uint8Array(await crypto.subtle.sign({name:'ECDSA',hash:'SHA-256'},pairs[active].privateKey,new TextEncoder().encode(input)));
        return input+'.'+btoa(String.fromCharCode(...bytes)).replace(/=/g,'').replace(/\+/g,'-').replace(/\//g,'_');
    }};
}"""
    val make = js("Function")("return (" + source + ")()")
    return make().unsafeCast<Promise<dynamic>>().await()
}

internal suspend fun token(f: dynamic, kid: String?): String = f.token(kid).unsafeCast<Promise<String>>().await()

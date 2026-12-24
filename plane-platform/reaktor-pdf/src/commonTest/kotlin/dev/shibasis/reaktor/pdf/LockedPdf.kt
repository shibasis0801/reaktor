package dev.shibasis.reaktor.pdf

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A one-page PDF that needs a password to be opened, locked with AES-256 as banks lock statements.
 * Written once by Apache PDFBox (`StandardProtectionPolicy`, key length 256) and kept here, so a
 * platform with no PDF writer of its own reads the same locked file the JVM suite writes.
 */
object LockedPdf {
    const val PASSWORD = "s3cret"
    const val SAYS = "Nobody without the password reads this."

    @OptIn(ExperimentalEncodingApi::class)
    val bytes: ByteArray get() = Base64.decode(BASE64)

    private const val BASE64 =
        "JVBERi0xLjYKJfbk/N8KMSAwIG9iago8PAovVHlwZSAvQ2F0YWxvZwovVmVyc2lvbiAvMS42Ci9QYWdlcyAyIDAgUgo+Pgpl" +
        "bmRvYmoKNyAwIG9iago8PAovTGVuZ3RoIDk2Ci9GaWx0ZXIgL0ZsYXRlRGVjb2RlCj4+CnN0cmVhbQ0KApGVUvQZsDgn2fha" +
        "k7OVy0zNQgrQwoVZKHr4oiwQEH1DH7xuXauog25XZO4wP++l6KhISFqUMG9wytmW/J7R7BDmMCseLNIfluB4joSmENMR/3of" +
        "079LmaFORCl93+GtDQplbmRzdHJlYW0KZW5kb2JqCjggMCBvYmoKPDwKL0xlbmd0aCAyMDgKL1R5cGUgL09ialN0bQovTiA1" +
        "Ci9GaWx0ZXIgL0ZsYXRlRGVjb2RlCi9GaXJzdCAyNwo+PgpzdHJlYW0NClF3vExbysnmgjV+dHNz9GRHD3VcyExa2/7SWz2Z" +
        "ovBVnbNB5fARmi7evRK235OB2fxzQCs8mImXd5SdERN6P914Gw8PUkKb1iMvbCYel0Rk1gMuR0I9QIH+QuJE8TUFPB7nl3FW" +
        "cujYtoaADSdMSyOgW9vPKN0ckASLy807FAM8NocyDrREvmEoF4VwIi9kE0Ml+z7XIcV5nHP9RcOZ3qiq7GIwnFgV/KI1s1yN" +
        "mtlkn+47qY0m6fb5J1R5ne93g1NEWAFu2SqTbZ/ZJiDGY+ANCmVuZHN0cmVhbQplbmRvYmoKOSAwIG9iago8PAovRmlsdGVy" +
        "IC9TdGFuZGFyZAovViA1Ci9SIDYKL0xlbmd0aCAyNTYKL1AgLTQKL1UgPDAwNkNGQzZFNDYzQjlENjczNzJGQzUwRURGMDZB" +
        "QjgxOUU0NDEyNURGRjE1NTM5MzQ5OTBEMTEwQjMxMDE1Nzg2RUI0OTM1MEEyRDRFRDE4OTEyNjk3QTU2MUNGQ0M5Nz4KL1VF" +
        "IDxDNzQyQjA3QkExOTZFODRFMzE3ODU3RTQwRDVDMEQ2NjUwMTIyRDIwRjJBNkQ3NjdBODRBMDVBOUFBRjdDMjZFPgovTyA8" +
        "RkRGMEM5MjQ0MEQ4RDMzNzAyQkJBNkNCODA4QkI0OTBBMTg0RjE4ODUzMTlDOTMzNzc1M0E3NjVBNTVBRUQwODFCQjc5QTE1" +
        "Q0IyQzkxRTIzQTE1QUVFNzkzODUwM0JGPgovT0UgPDNGQ0QzOTYxMEE4NEJBRDAzMzc4OTk2NDgzMEQ4ODVEQjk1NzJCMDBB" +
        "NUE1NTkwMjQzODIyMTY2Qjk0OURDQjA+Ci9DRiA8PAovU3RkQ0YgPDwKL0NGTSAvQUVTVjMKL0xlbmd0aCAyNTYKPj4KPj4K" +
        "L1N0bUYgL1N0ZENGCi9TdHJGIC9TdGRDRgovUGVybXMgPDMxQ0NFRUVEOTM1NDY5OTQ4RDRDREQzRkYxNjk2MUREPgo+Pgpl" +
        "bmRvYmoKMTAgMCBvYmoKPDwKL0xlbmd0aCA0MQovUm9vdCAxIDAgUgovRW5jcnlwdCA5IDAgUgovSUQgWzw3MkFFREZBRjk2" +
        "NTU1RDJGM0QwQ0U5RTA3MjJEOEQ0N0JCMzZBOTQ3NUE2RkU0RDk1Q0Y5MzVEQzRCRjlERjRCPiA8NzJBRURGQUY5NjU1NUQy" +
        "RjNEMENFOUUwNzIyRDhENDdCQjM2QTk0NzVBNkZFNEQ5NUNGOTM1REM0QkY5REY0Qj5dCi9UeXBlIC9YUmVmCi9TaXplIDEx" +
        "Ci9JbmRleCBbMCAxMF0KL1cgWzEgMiAxXQovRmlsdGVyIC9GbGF0ZURlY29kZQo+PgpzdHJlYW0NCnicY2Bg+M/IwM/AxMAB" +
        "woxAzATEzEDMwsjgx8DI8J2BkUmPAQA1fwLEDQplbmRzdHJlYW0KZW5kb2JqCnN0YXJ0eHJlZgoxMDg2CiUlRU9GCg=="
}

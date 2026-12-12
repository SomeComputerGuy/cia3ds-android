package io.github.cia3ds.seed

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class SeedFetcher(private val appCtx: Context) {

    private val seedDir: File = appCtx.cacheDir.resolve("seeds").apply { mkdirs() }

    // isCancelled is the caller's cancellation signal for the
    // native-callback path, where this fetch runs under runBlocking
    // inside a NonCancellable native call: the coroutine context
    // here can never be cancelled (the shield above it), but the
    // caller's own job can -- the callback wires its job in so a
    // cancel lands between country attempts instead of after all
    // of them (~45 s of connect/read timeouts). Cancellation
    // throws CancellationException, never a null seed: the
    // callback folds it to null at the JNI boundary.
    suspend fun fetch(
        titleIdHex: String,
        log: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            val tid = titleIdHex.lowercase(Locale.US).removePrefix("0x")
            if (tid.length != 16) {
                log("seed: invalid title id '$titleIdHex'")
                return@withContext null
            }

            val cached = File(seedDir, "$tid.bin")
            if (cached.exists()) {
                when (cached.length()) {
                    16L -> {
                        log("seed: cache hit for $tid")
                        return@withContext cached.readBytes()
                    }
                    0L -> {
                        log("seed: cache says no CDN seed for $tid")
                        return@withContext null
                    }
                    else -> {
                        log("seed: corrupt cache for $tid (${cached.length()} bytes), re-fetching")
                        cached.delete()
                    }
                }
            }

            // A recent connect-level failure (dead route, DNS,
            // timeout -- see the catch below) is remembered
            // process-wide for a few minutes: without it every
            // title and every preview tile would pay its own
            // failed connect on an INTERNET-but-dead network.
            if (SystemClock.elapsedRealtime() < cdnUnreachableUntilMs) {
                log("seed: CDN unreachable recently; skipping")
                return@withContext null
            }

            if (!isOnline()) {
                log("seed: offline; no seed fetched")
                return@withContext null
            }

            var allCountriesReturned404 = true
            for (country in COUNTRIES) {
                currentCoroutineContext().ensureActive()
                if (isCancelled()) {
                    log("seed: cancelled")
                    throw CancellationException("seed fetch cancelled")
                }
                val tidUpper = tid.uppercase(Locale.US)
                val url = URL("https://kagiya-ctr.cdn.nintendo.net/title/0x$tidUpper/ext_key?country=$country")
                Log.d("SeedFetcher", "GET $url")
                try {
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5_000
                        readTimeout = 5_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "cia3dsnds-android")
                        requestMethod = "GET"
                        if (this is HttpsURLConnection) {
                            cdnSocketFactory()?.let { sslSocketFactory = it }
                            hostnameVerifier = cdnHostnameVerifier
                        }
                    }
                    try {
                        val code = conn.responseCode
                        when (code) {
                            200 -> {
                                val bytes = conn.inputStream.use { it.readBytes() }
                                if (bytes.size == 16) {
                                    cached.writeBytes(bytes)
                                    log("seed: got per-title seed from CDN ($country)")
                                    return@withContext bytes
                                }
                                Log.w("SeedFetcher", "bad response size ${bytes.size} from $country")
                                allCountriesReturned404 = false
                            }
                            404 -> {
                                Log.d("SeedFetcher", "404 from $country")
                            }
                            else -> {
                                Log.w("SeedFetcher", "HTTP $code from $country")
                                allCountriesReturned404 = false
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.w("SeedFetcher", "fetch failed for $tid ($country)", t)
                    allCountriesReturned404 = false
                    // Every country is the same host (only the
                    // country query differs), so a connect-level
                    // failure -- no route, DNS, timeout, TLS --
                    // will fail the same way for each remaining
                    // country: stop after the first instead of
                    // paying its timeout per country, and note the
                    // CDN unreachable process-wide (see the check
                    // above) so later lookups skip the attempt
                    // entirely. A answered HTTP status above still
                    // tries the next country.
                    if (t is IOException) {
                        cdnUnreachableUntilMs =
                            SystemClock.elapsedRealtime() + CDN_UNREACHABLE_TTL_MS
                        break
                    }
                }
            }

            if (allCountriesReturned404) {
                log("seed: not on CDN; no seed fetched")
                try { cached.createNewFile() } catch (_: Throwable) {}
            } else {
                log("seed: CDN unreachable for $tid; no seed fetched (no negative cache written)")
            }
            null
        }

    private fun isOnline(): Boolean {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        // VALIDATED would also require Android's probe of
        // connectivitycheck.gstatic.com to succeed, which fails on
        // networks that block Google but reach the CDN, so
        // INTERNET alone is the test here; no active network or no
        // INTERNET capability still means offline. A dead network
        // that passes this test pays at most the first lookup's
        // connect attempt (the 5 s timeouts above do not cover
        // DNS): the catch in fetch() then notes the CDN
        // unreachable process-wide for a few minutes, so later
        // lookups answer offline at once instead of each paying
        // its own failed connect.
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun cdnSocketFactory(): SSLSocketFactory? {
        cachedFactory?.let { return it }
        return synchronized(SeedFetcher) {
            cachedFactory ?: runCatching {
                val cert = appCtx.assets.open(CDN_CERT_ASSET).use { input ->
                    CertificateFactory.getInstance("X.509")
                        .generateCertificate(input) as X509Certificate
                }
                val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("cdn-nintendo", cert)
                }
                val tmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm()
                ).apply { init(ks) }
                val tms = tmf.trustManagers.filterIsInstance<X509TrustManager>()
                val ctx = SSLContext.getInstance("TLS").apply {
                    init(null, tms.toTypedArray(), null)
                }
                ctx.socketFactory
            }.getOrNull().also { cachedFactory = it }
        }
    }

    companion object {
        private const val CDN_CERT_ASSET = "cdn-nintendo-leaf.pem"
        private const val CDN_HOST = "kagiya-ctr.cdn.nintendo.net"
        @Volatile private var cachedFactory: SSLSocketFactory? = null

        // Process-wide "CDN unreachable" note (see fetch()): the
        // elapsed-realtime deadline until which lookups answer
        // offline at once. A fresh SeedFetcher is built per job
        // and per preview, so this cannot live on the instance.
        // Expiry alone clears it; a network that comes back is
        // retried after the TTL at the latest.
        @Volatile private var cdnUnreachableUntilMs = 0L
        private const val CDN_UNREACHABLE_TTL_MS = 3 * 60 * 1000L

        private val cdnHostnameVerifier = HostnameVerifier { hostname, session: SSLSession ->
            if (hostname != CDN_HOST) return@HostnameVerifier false
            val peer = session.peerCertificates.firstOrNull() as? X509Certificate
                ?: return@HostnameVerifier false
            val cn = peer.subjectX500Principal.name
                .split(',').map { it.trim() }
                .firstOrNull { it.startsWith("CN=") }?.removePrefix("CN=")
            cn == "*.cdn.nintendo.net"
        }

        private val COUNTRIES = listOf("US", "JP", "GB", "DE", "FR", "ES", "IT", "NL", "AU")
    }
}

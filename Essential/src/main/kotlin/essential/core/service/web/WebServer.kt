package essential.core.service.web

import arc.util.Log
import essential.core.service.web.WebService.Companion.bundle
import essential.core.service.web.WebService.Companion.conf
import essential.core.service.web.auth.AuthController
import essential.core.service.web.auth.UserSession
import essential.core.service.web.auth.account
import essential.core.service.web.auth.authRoutes
import essential.core.service.web.maps.MapController
import essential.core.service.web.maps.mapRoutes
import essential.core.service.web.statistics.StatisticsController
import essential.core.service.web.statistics.statisticsRoutes
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import kotlinx.serialization.json.Json
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.minutes

/** Answers, and returns true, when a body must not be received: its size is unknown or over [limit] bytes. */
internal suspend fun ApplicationCall.refuseBodyOver(limit: Long): Boolean {
    // Netty keeps a Content-Length beside "Transfer-Encoding: chunked" on an HTTP/1.0 request, and the length
    // it announces then bounds nothing
    val length = request.contentLength().takeIf { request.headers[HttpHeaders.TransferEncoding] == null }
    if (length != null && length <= limit) return false
    respond(if (length == null) HttpStatusCode.LengthRequired else HttpStatusCode.PayloadTooLarge)
    return true
}

private val SecurityHeaders = createApplicationPlugin("SecurityHeaders") {
    onCall { call ->
        call.response.header("X-Frame-Options", "DENY")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "same-origin")
    }
}

class WebServer {
    lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    var boundPort: Int = 0

    val authController = AuthController()
    val mapController = MapController()
    val statisticsController = StatisticsController()

    // Configure the application module
    private fun configureModule(application: Application) {
        require(conf.sessionSecret.length >= 32) {
            "Web sessions require a configured sessionSecret of at least 32 characters"
        }
        // The server enforces this as a session age now, so zero or less is no longer "until the browser
        // closes" - it is a login already expired by the time the response carrying it arrives.
        require(conf.sessionDuration > 0) {
            "Web sessions require a sessionDuration greater than zero"
        }
        val (encryptionKey, signingKey) = sessionKeys(conf.sessionSecret)

        with(application) {
            // Initialize controllers
            mapController.init(this)
            statisticsController.init(this)

            // Install necessary plugins
            install(SecurityHeaders)
            install(ContentNegotiation) {
                json(Json {
                    prettyPrint = true
                    isLenient = true
                })
            }

            install(Sessions) {
                cookie<UserSession>("USER_SESSION") {
                    cookie.path = "/"
                    cookie.maxAgeInSeconds = conf.sessionDuration
                    cookie.secure = conf.secureCookie
                    cookie.httpOnly = true
                    // another site's form or script must not act with a visitor's session
                    cookie.extensions["SameSite"] = "lax"

                    transform(
                        SessionTransportTransformerEncrypt(
                            encryptionKey,
                            signingKey
                        )
                    )
                }
            }

            install(Authentication) {
                session<UserSession>("auth-session") {
                    validate { session ->
                        session.takeIf { it.account() != null }
                    }
                    challenge {
                        call.respond(HttpStatusCode.Unauthorized)
                    }
                }
            }

            install(RateLimit) {
                register {
                    rateLimiter(limit = WebServerTuning.RATE_LIMIT_REQUESTS, refillPeriod = WebServerTuning.RATE_LIMIT_REFILL_MINUTES.minutes)
                    requestKey { call ->
                        call.request.local.remoteAddress
                    }
                }
            }

            // Configure routing
            routing {
                staticResources("/", "/web")

                rateLimit {
                    authRoutes(authController)
                    mapRoutes(mapController)
                    registerAchievementRoutesIfAvailable()
                    statisticsRoutes(statisticsController)
                }
            }
        }
    }

    /** The achievements endpoint is optional when the achievements module is omitted. */
    private fun Route.registerAchievementRoutesIfAvailable() {
        try {
            Class.forName("essential.core.service.web.achievement.AchievementWebModule")
                .getMethod("registerRoutes", Route::class.java)
                .invoke(null, this)
        } catch (_: ClassNotFoundException) {
            // The modular artifact intentionally excludes the achievements endpoint.
        } catch (e: ReflectiveOperationException) {
            Log.err("Failed to register optional achievements web routes", e)
        }
    }

    private fun sessionKeys(secret: String): Pair<SecretKeySpec, SecretKeySpec> {
        val digest = MessageDigest.getInstance("SHA-512")
            .digest(secret.toByteArray(StandardCharsets.UTF_8))
        // Ktor's session transformer uses this value as both the AES key and IV;
        // its supported transport format therefore requires exactly 16 bytes.
        return SecretKeySpec(digest.copyOfRange(0, 16), "AES") to
            SecretKeySpec(digest.copyOfRange(16, 48), "HmacSHA256")
    }

    fun start() = synchronized(this@WebServer) {
        val isTest = try {
            Class.forName("org.junit.Test")
            true
        } catch (e: ClassNotFoundException) {
            false
        }

        boundPort = if (isTest) {
            try {
                ServerSocket(0).use { it.localPort }
            } catch (e: Exception) {
                (45000..60000).random()
            }
        } else {
            conf.port
        }

        // Create the server with a regular function
        server = embeddedServer(
            factory = Netty,
            // Netty's defaults size every pool by core count, and connections are handed to its
            // threads round-robin, so a 16-core host grew ~30 threads per server for an admin panel
            configure = {
                connector { port = boundPort }
                connectionGroupSize = 1
                workerGroupSize = 2
                callGroupSize = 2
            }
        ) {
            configureModule(this)
        }

        server.start(false)
        Log.info(bundle["web.server.started", boundPort.toString()])
    }

    fun stop() {
        if (::server.isInitialized) {
            server.stop(1000, 2000)
            Log.info(bundle["web.server.stopped"])
        }
    }
}

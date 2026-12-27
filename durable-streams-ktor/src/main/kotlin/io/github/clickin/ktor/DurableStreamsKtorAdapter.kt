package io.github.clickin.ktor

import io.github.clickin.server.core.DurableStreamsHandler
import io.github.clickin.server.core.HttpMethod
import io.github.clickin.server.core.ResponseBody
import io.github.clickin.server.core.ServerRequest
import io.github.clickin.server.core.ServerResponse
import io.github.clickin.server.core.SseFrame
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondTextWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.Writer
import java.net.URI
import java.util.LinkedHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Flow

/**
 * Ktor server adapter for Durable Streams.
 *
 * Usage:
 * ```kotlin
 * routing {
 *     route("{path...}") {
 *         handle {
 *             DurableStreamsKtorAdapter.handle(call, handler)
 *         }
 *     }
 * }
 * ```
 */
object DurableStreamsKtorAdapter {
    /**
     * Handles an incoming Ktor call using the Durable Streams handler.
     *
     * @param call the Ktor application call
     * @param handler the Durable Streams handler instance
     */
    suspend fun handle(call: ApplicationCall, handler: DurableStreamsHandler) {
        val request = toEngineRequest(call)
        val response = withContext(Dispatchers.IO) { handler.handle(request) }
        sendResponse(call, response)
    }

    private suspend fun toEngineRequest(call: ApplicationCall): ServerRequest {
        val request = call.request
        val method = HttpMethod.valueOf(request.httpMethod.value)
        val uri = toAbsoluteUri(request)
        val headers = LinkedHashMap<String, MutableList<String>>()
        for (name in request.headers.names()) {
            headers[name] = request.headers.getAll(name)?.toMutableList() ?: mutableListOf()
        }

        val bytes = runCatching { call.receive<ByteArray>() }.getOrDefault(ByteArray(0))
        val body = if (bytes.isEmpty()) null else ByteArrayInputStream(bytes)
        return ServerRequest(method, uri, headers, body)
    }

    private fun toAbsoluteUri(request: ApplicationRequest): URI {
        val scheme = request.headers[HttpHeaders.XForwardedProto] ?: "http"
        val host = request.headers[HttpHeaders.Host] ?: "localhost"
        return URI.create("$scheme://$host${request.uri}")
    }

    private suspend fun sendResponse(call: ApplicationCall, response: ServerResponse) {
        val body = response.body()
        val isSse = body is ResponseBody.Sse

        response.headers().forEach { (name, values) ->
            if (isSse && name.equals(HttpHeaders.ContentType, ignoreCase = true)) {
                return@forEach
            }
            values.forEach { value ->
                call.response.header(name, value)
            }
        }

        val status = HttpStatusCode.fromValue(response.status())
        when (body) {
            is ResponseBody.Empty -> call.respond(status)
            is ResponseBody.Bytes -> call.respondBytes(body.bytes(), status = status)
            is ResponseBody.FileRegion -> call.respondOutputStream(status = status) {
                body.region().writeTo(this)
            }
            is ResponseBody.Sse -> {
                call.response.header(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())
                try {
                    call.respondTextWriter(status = status) {
                        streamSse(this, body.publisher())
                    }
                } catch (ex: Throwable) {
                    if (!isClientDisconnect(ex)) {
                        throw ex
                    }
                }
            }
        }
    }

    private fun isClientDisconnect(throwable: Throwable): Boolean {
        return when (throwable) {
            is ClosedByteChannelException,
            is ChannelWriteException,
            is java.io.IOException -> true
            else -> throwable.cause?.let { isClientDisconnect(it) } ?: false
        }
    }

    private suspend fun streamSse(writer: Writer, publisher: Flow.Publisher<SseFrame>) {
        withContext(Dispatchers.IO) {
            val done = CountDownLatch(1)
            publisher.subscribe(object : Flow.Subscriber<SseFrame> {
                private var subscription: Flow.Subscription? = null

                override fun onSubscribe(subscription: Flow.Subscription) {
                    this.subscription = subscription
                    subscription.request(Long.MAX_VALUE)
                }

                override fun onNext(item: SseFrame) {
                    try {
                        writer.write(item.render())
                        if (item.event() == "control") writer.flush()
                    } catch (ex: Exception) {
                        subscription?.cancel()
                        done.countDown()
                    }
                }

                override fun onError(throwable: Throwable) {
                    done.countDown()
                }

                override fun onComplete() {
                    done.countDown()
                }
            })
            done.await()
        }
    }
}

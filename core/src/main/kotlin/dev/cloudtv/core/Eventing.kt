package dev.cloudtv.core

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Minimal GENA publisher. UPnP requires it because some state variables are evented.
 *
 * Callbacks are only accepted when they point back at the subscriber, so this phone cannot be used
 * to send requests to third parties.
 */
class Eventing(
    private val lan: Lan,
    private val currentState: (service: String) -> List<Pair<String, String>>,
) {
    private class Subscription(val service: String, val callback: URI, @Volatile var expiresAt: Long) {
        var sequence = 0L
    }

    private val subscriptions = LinkedHashMap<String, Subscription>()
    private val sender = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "gena").apply { isDaemon = true } }

    fun handle(service: String, request: HttpRequest): HttpResponse {
        val sid = request.header("sid")
        return when (request.method) {
            "SUBSCRIBE" -> if (sid != null) renew(sid, request) else subscribe(service, request)
            "UNSUBSCRIBE" -> synchronized(subscriptions) {
                if (sid != null && subscriptions.remove(sid) != null) HttpResponse(200) else HttpResponse(412)
            }
            else -> HttpResponse(405, listOf("Allow" to "SUBSCRIBE, UNSUBSCRIBE"))
        }
    }

    private fun subscribe(service: String, request: HttpRequest): HttpResponse {
        if (request.header("nt") != "upnp:event") return HttpResponse(412)
        val callback = CALLBACK.findAll(request.header("callback").orEmpty())
            .mapNotNull { runCatching { URI(it.groupValues[1]) }.getOrNull() }
            .firstOrNull { it.scheme == "http" && it.host == request.client.hostAddress && it.port in 1..65535 }
            ?: return HttpResponse(412)
        val sid = "uuid:${UUID.randomUUID()}"
        val subscription = Subscription(service, callback, expiry())
        synchronized(subscriptions) {
            subscriptions.values.removeAll { it.expiresAt < System.nanoTime() }
            if (subscriptions.size >= MAX_SUBSCRIPTIONS) subscriptions.remove(subscriptions.keys.first())
            subscriptions[sid] = subscription
        }
        send(sid, subscription)
        return accepted(sid)
    }

    private fun renew(sid: String, request: HttpRequest): HttpResponse {
        if (request.header("nt") != null || request.header("callback") != null) return HttpResponse(400)
        val subscription = synchronized(subscriptions) { subscriptions[sid] } ?: return HttpResponse(412)
        subscription.expiresAt = expiry()
        return accepted(sid)
    }

    private fun accepted(sid: String) = HttpResponse(200, listOf("SID" to sid, "TIMEOUT" to "Second-$TIMEOUT_SECONDS"))

    /** Tells every live subscriber of [service] about the current state. */
    fun publish(service: String) {
        synchronized(subscriptions) {
            subscriptions.values.removeAll { it.expiresAt < System.nanoTime() }
            subscriptions.filterValues { it.service == service }.toList()
        }.forEach { (sid, subscription) -> send(sid, subscription) }
    }

    fun stop() {
        synchronized(subscriptions) { subscriptions.clear() }
        sender.shutdownNow()
    }

    private fun send(sid: String, subscription: Subscription) {
        try {
            // The subscriber must see the SUBSCRIBE response before the first event.
            sender.schedule({ notify(sid, subscription) }, 100, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // Stopping.
        }
    }

    private fun notify(sid: String, subscription: Subscription) {
        val body = buildString {
            append("<?xml version=\"1.0\"?>\n<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">")
            currentState(subscription.service).forEach { (name, value) ->
                append("<e:property><").append(name).append('>').append(xmlEscape(value)).append("</").append(name).append("></e:property>")
            }
            append("</e:propertyset>")
        }.toByteArray()
        val uri = subscription.callback
        val path = uri.rawPath.orEmpty().ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        val head = "NOTIFY $path HTTP/1.1\r\nHOST: ${uri.host}:${uri.port}\r\nCONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n" +
            "CONTENT-LENGTH: ${body.size}\r\nNT: upnp:event\r\nNTS: upnp:propchange\r\nSID: $sid\r\n" +
            "SEQ: ${subscription.sequence}\r\nCONNECTION: close\r\n\r\n"
        try {
            Socket().use { socket ->
                lan.binder.bind(socket)
                socket.connect(InetSocketAddress(uri.host, uri.port), 2000)
                socket.soTimeout = 2000
                socket.getOutputStream().apply {
                    write(head.toByteArray(Charsets.ISO_8859_1))
                    write(body)
                    flush()
                }
                socket.getInputStream().read()
            }
            subscription.sequence = if (subscription.sequence >= 0xFFFF_FFFFL) 1 else subscription.sequence + 1
        } catch (_: IOException) {
            // The subscriber is gone. Its subscription expires on its own.
        }
    }

    private fun expiry() = System.nanoTime() + TIMEOUT_SECONDS * 1_000_000_000L

    private companion object {
        const val TIMEOUT_SECONDS = 1800L
        const val MAX_SUBSCRIPTIONS = 16
        val CALLBACK = Regex("<([^>]+)>")
    }
}

package dev.cloudtv.core

import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpTest {
    private val messages = SsdpMessages("abc", "http://192.0.2.7:5000/device.xml", "test/1")

    private fun search(target: String, man: String = "\"ssdp:discover\"", mx: String = "MX: 2\r\n") =
        messages.answer("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: $man\r\n${mx}ST: $target\r\n\r\n")

    private fun field(message: String, name: String) =
        message.split("\r\n").first { it.startsWith("$name:", ignoreCase = true) }.substringAfter(':').trim()

    @Test
    fun `answers each target with matching ST and USN`() {
        val expected = mapOf(
            "upnp:rootdevice" to "uuid:abc::upnp:rootdevice",
            "uuid:abc" to "uuid:abc",
            Upnp.DEVICE to "uuid:abc::${Upnp.DEVICE}",
            Upnp.CONTENT_DIRECTORY to "uuid:abc::${Upnp.CONTENT_DIRECTORY}",
            Upnp.CONNECTION_MANAGER to "uuid:abc::${Upnp.CONNECTION_MANAGER}",
        )
        for ((target, usn) in expected) {
            val message = search(target)!!.messages.single()
            assertTrue(message.startsWith("HTTP/1.1 200 OK\r\n") && message.endsWith("\r\n\r\n"))
            assertEquals(target, field(message, "ST"))
            assertEquals(usn, field(message, "USN"))
            assertEquals("http://192.0.2.7:5000/device.xml", field(message, "LOCATION"))
        }
        assertEquals(expected.keys, search("ssdp:all")!!.messages.map { field(it, "ST") }.toSet())
    }

    @Test
    fun `ignores other devices, malformed searches and notifications`() {
        assertNull(search("urn:schemas-upnp-org:device:MediaRenderer:1"))
        assertNull(search("uuid:other"))
        assertNull(search("ssdp:all", man = "\"other\""))
        assertNull(messages.answer(messages.alive().first()))
        assertNull(messages.answer(""))
        assertNull(messages.answer("M-SEARCH * HTTP/1.1\r\n\r\n"))
    }

    @Test
    fun `bounds the response delay`() {
        assertEquals(2, search("ssdp:all")!!.maxDelaySeconds)
        assertEquals(3, search("ssdp:all", mx = "MX: 9999\r\n")!!.maxDelaySeconds)
        assertEquals(0, search("ssdp:all", mx = "")!!.maxDelaySeconds)
    }

    @Test
    fun `announces and withdraws the same names`() {
        assertEquals(messages.alive().map { field(it, "USN") }, messages.byebye().map { field(it, "USN") })
        assertTrue(messages.alive().all { field(it, "NTS") == "ssdp:alive" && "LOCATION" in it })
        assertTrue(messages.byebye().all { field(it, "NTS") == "ssdp:byebye" })
    }

    @Test
    fun `admits only the local subnet`() {
        val lan = Lan(InetAddress.getByName("192.168.4.20") as Inet4Address, 22, loopback.networkInterface)
        for (inside in listOf("192.168.4.1", "192.168.7.254")) assertTrue(inside, lan.contains(InetAddress.getByName(inside)))
        for (outside in listOf("192.168.8.1", "10.0.0.1", "100.64.0.1", "8.8.8.8", "::1", "fe80::1")) assertFalse(outside, lan.contains(InetAddress.getByName(outside)))
    }
}

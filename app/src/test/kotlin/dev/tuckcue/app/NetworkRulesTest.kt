package dev.tuckcue.app

import dev.tuckcue.app.network.Connection
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.NetworkPolicy
import dev.tuckcue.app.network.Purpose
import dev.tuckcue.app.network.UrlRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NetworkRulesTest {
    @Test
    fun aPrivateLinkWrittenAcrossPathSegmentsIsStillJudged() {
        for (url in listOf(
            "https://reader.example.org/https://docs.google.com/document/d/synthetic",
            "https://reader.example.org/go/https:/drive.google.com/file/d/synthetic",
        )) {
            assertTrue(url, UrlRules.sensitive(url))
        }
        assertFalse(UrlRules.sensitive("https://reader.example.org/https://example.com/an/article"))
    }

    @Test
    fun offlineClosesEveryPurposeAndOnlyCloudOpensAi() {
        for (purpose in Purpose.entries) {
            for (connection in Connection.entries) {
                assertEquals(Gate.OFFLINE_MODE, NetworkPolicy.check(purpose, NetworkMode.OFFLINE, false, connection))
            }
        }
        assertEquals(Gate.NOT_CLOUD_MODE, NetworkPolicy.check(Purpose.AI, NetworkMode.LOCAL, false, Connection.UNMETERED))
        assertEquals(Gate.OPEN, NetworkPolicy.check(Purpose.IMAGE, NetworkMode.LOCAL, false, Connection.METERED))
        assertEquals(Gate.METERED, NetworkPolicy.check(Purpose.PAGE, NetworkMode.CLOUD, true, Connection.METERED))
        assertEquals(Gate.NO_NETWORK, NetworkPolicy.check(Purpose.AI, NetworkMode.CLOUD, false, Connection.NONE))
    }

    @Test
    fun httpIsUpgradedAndUnsafeAddressesAreRefused() {
        assertEquals("https://example.com/a", UrlRules.parse("http://example.com/a").toString())
        assertNull(UrlRules.parse("file:///data/data/dev.tuckcue.app"))
        assertNull(UrlRules.parse("content://media/external/1"))
        assertNull(UrlRules.parse("javascript:alert(1)"))
        listOf(
            "https://localhost/", "https://router.local/", "https://intranet/", "https://printer.lan/", "https://x.internal/",
            "https://127.0.0.1/", "https://127.1/", "https://2130706433/", "https://0x7f.0.0.1/", "https://0177.0.0.1/",
            "https://[::1]/", "https://[fd00::1]/", "https://192.168.1.1/", "https://8.8.8.8/", "https://localhost./",
            "https://user:secret@example.com/", "https://example.com:8443/", "https://svc.home.arpa/",
        ).forEach { assertNotNull(it, UrlRules.parse(it)?.let(UrlRules::unsafe) ?: if (UrlRules.parse(it) == null) "unparsed" else null) }
        assertNull(UrlRules.unsafe(UrlRules.parse("https://www.example.co.in/path?q=1")!!))
    }

    @Test
    fun privateAndSpecialAddressesAreNotPublic() {
        listOf(
            "0.0.0.0", "10.1.2.3", "100.64.0.1", "127.0.0.1", "169.254.169.254", "172.16.0.1", "172.31.255.255", "192.168.0.1",
            "192.0.2.1", "198.18.0.1", "224.0.0.1", "255.255.255.255", "::", "::1", "fe80::1", "fd12::1", "fc00::1",
            "::ffff:127.0.0.1", "::ffff:192.168.0.1", "64:ff9b::a00:1", "2002:c0a8:0101::1", "ff02::1",
        ).forEach { assertFalse(it, UrlRules.isPublicAddress(InetAddress.getByName(it))) }
        listOf("93.184.215.14", "1.1.1.1", "172.32.0.1", "2606:4700::6810:84e5").forEach {
            assertTrue(it, UrlRules.isPublicAddress(InetAddress.getByName(it)))
        }
    }

    @Test
    fun aSensitiveLinkStaysSensitiveInsideAnotherLink() {
        val signed = "https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3Dx%26signature%3Dabc"
        listOf(
            "https://www.youtube.com/oembed?format=json&url=$signed",
            "https://www.tiktok.com/oembed?url=https%3A%2F%2Fwww.tiktok.com%2F%40a%2Fvideo%2F1%3Ftoken%3Dabc",
            "https://www.google.com/url?q=https%3A%2F%2Fdocs.google.com%2Fdocument%2Fd%2F1%2Fedit",
            "https://l.facebook.com/l.php?u=https%3A%2F%2Fexample.com%2Fusers%2Fpassword%2Fedit%3Freset_password_token%3Da",
            // Encoded twice.
            "https://r.example.com/?to=https%253A%252F%252Fexample.com%252Ffile%253Ftoken%253Dabc",
            "https://example.com/out/https%3A%2F%2Fexample.com%2Funsubscribe",
            "https://example.com/go?next=//meet.google.com/abc-defg-hij",
            "https://example.com/#redirect=https%3A%2F%2Fexample.com%2F%3Ftoken%3Dabc",
        ).forEach { assertTrue(it, UrlRules.sensitive(it)) }
        listOf(
            "https://www.youtube.com/oembed?format=json&url=https%3A%2F%2Fyoutu.be%2Fabc%3Fsi%3Dx",
            "https://www.google.com/url?q=https%3A%2F%2Fexample.com%2Farticle%3Fid%3D4",
            "https://example.com/search?q=what+is+100%25+cotton",
        ).forEach { assertFalse(it, UrlRules.sensitive(it)) }
    }

    @Test
    fun signedAndPrivateLookingLinksAreNotFetchedAutomatically() {
        listOf(
            "https://example.com/file?X-Amz-Signature=abc", "https://example.com/?token=abc", "https://example.com/r?code=123",
            "https://docs.google.com/document/d/1/edit", "https://company.sharepoint.com/x", "https://meet.google.com/abc-defg-hij",
            "https://example.com/unsubscribe", "https://example.com/account/reset-password", "https://example.com/s/aB3dE5gH7jK9mN1pQ3sT5vW7yZ9bD1fH",
            "https://example.com/#access_token=abc", "https://chat.whatsapp.com/ABCDEF",
            "https://example.com/users/password/edit?reset_password_token=abc", "https://example.com/users/confirmation?confirmation_token=abc",
            "https://example.com/users/invitation/accept?invitation_token=abc",
            "https://example.com/password/reset/0123456789abcdef0123456789abcdef", "https://example.com/accounts/reset/MQ/abc-123/",
            "https://example.com/verify-email/abc123", "https://example.com/confirm_email/abc123",
            "https://docs.google.com./document/d/1/edit",
        ).forEach { assertTrue(it, UrlRules.sensitive(it)) }
        listOf(
            "https://example.com/how-to-delete-files", "https://www.youtube.com/watch?v=jNQXAC9IVRw&si=x",
            "https://example.com/news/2027/01/05/a-very-long-article-slug-with-many-words-2027",
            "https://en.wikipedia.org/wiki/Android", "https://example.com/?utm_source=x&id=4",
        ).forEach { assertFalse(it, UrlRules.sensitive(it)) }
    }
}

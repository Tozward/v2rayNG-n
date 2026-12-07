package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.SettingsManager.DnsServerAddress
import com.v2ray.ang.util.Utils
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DnsServerListTest {

    @Test
    fun preservesOrderAndNormalizesUdpLiteralsWithoutChangingTheirPorts() {
        assertEquals(
            listOf(
                DnsServerAddress("127.0.0.1"),
                DnsServerAddress("2001:db8::1", 5353),
                DnsServerAddress("https://dns.example/dns-query"),
                DnsServerAddress("tcp+local://[::1]:54"),
            ),
            SettingsManager.parseCoreDnsServers(
                " udp://127.0.0.1:53, UDP://[2001:db8::1]:5353, https://dns.example/dns-query, tcp+local://[::1]:54 ",
                domestic = false,
            )
        )
    }

    @Test
    fun directDoqAliasRetainsPortAndRemoteDoesNotSilentlySwitchToDirect() {
        val endpoint = "quic://dns.example:8853"
        assertEquals(listOf(DnsServerAddress("quic+local://dns.example:8853")),
            SettingsManager.parseCoreDnsServers(endpoint, domestic = true))
        assertEquals(R.string.title_pref_remote_dns, assertThrows(SettingsManager.InvalidDnsPreference::class.java) {
            SettingsManager.parseCoreDnsServers(endpoint, domestic = false)
        }.title)
        assertEquals(listOf(DnsServerAddress("quic+local://dns.example:8853")),
            SettingsManager.parseCoreDnsServers("quic+local://dns.example:8853", domestic = false))
    }

    @Test
    fun defaultsOnlyWhenUnsetAndRejectsInvalidEntriesWithoutLeakingThem() {
        assertEquals(listOf(DnsServerAddress(AppConfig.DNS_PROXY)),
            SettingsManager.parseCoreDnsServers(null, domestic = false))
        assertEquals(listOf(DnsServerAddress(AppConfig.DNS_DIRECT)),
            SettingsManager.parseCoreDnsServers("  ", domestic = true))
        for (value in listOf(",", "1.1.1.1, udp://dns.example", "udp://[::1]:", "udp://[::1]:65536",
            "udp://127.0.0.1:0", "quic://dns.example/path", "https://user:secret@dns.example", "[::1]:53")) {
            val failure = assertThrows(SettingsManager.InvalidDnsPreference::class.java) {
                SettingsManager.parseCoreDnsServers(value, domestic = true)
            }
            assertEquals(R.string.title_pref_domestic_dns, failure.title)
            assertEquals("Invalid DNS server preference", failure.message)
        }
    }

    @Test
    fun createsExactLoopbackRulesOnlyForDispatcherBackedTransports() {
        val rules = SettingsManager.parseCoreDnsServers(
            "udp://127.0.0.2:5353, tcp://[0:0:0:0:0:0:0:1], tcp+local://127.0.0.1, quic+local://127.0.0.1, 1.1.1.1",
            domestic = false,
        ).map(DnsServerAddress::remoteLoopbackRule)
        assertEquals(listOf("127.0.0.2/32"), rules[0]?.ip)
        assertEquals("5353", rules[0]?.port)
        assertEquals("udp", rules[0]?.network)
        assertEquals(listOf(AppConfig.TAG_DNS), rules[0]?.inboundTag)
        assertEquals(listOf("0:0:0:0:0:0:0:1/128"), rules[1]?.ip)
        assertEquals("53", rules[1]?.port)
        assertEquals("tcp", rules[1]?.network)
        rules.drop(2).forEach { assertNull(it) }
    }

    @Test
    fun vpnDnsOnlyAcceptsPureIpAddresses() {
        assertEquals(
            listOf("1.1.1.1", "2606:4700:4700::1111"),
            SettingsManager.parseDnsServers("1.1.1.1, https://x.test, 2606:4700:4700::1111") { Utils.isPureIpAddress(it) }
        )
    }
}

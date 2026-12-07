package dev.ratelimiter.gateway.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpTest {

    @Test
    void parsesIpv4() {
        assertThat(ClientIp.parse(" 203.0.113.7 ")).map(InetAddress::getHostAddress).contains("203.0.113.7");
    }

    @Test
    void parsesIpv6WithAndWithoutBrackets() {
        assertThat(ClientIp.parse("2001:db8::1")).isPresent();
        assertThat(ClientIp.parse("[2001:db8::1]")).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "localhost", "evil.example.com", "256.1.1.1", "1.2.3", "1.2.3.4.5",
            "2001:db8::zz", "fe80::1%eth0", "unknown", "1.2.3.4; DROP"})
    void rejectsAnythingThatIsNotAnIpLiteralWithoutDnsLookups(String value) {
        assertThat(ClientIp.parse(value)).isEmpty();
    }

    @Test
    void ipv4BucketIsTheAddress() {
        assertThat(ClientIp.bucketId(ClientIp.parse("203.0.113.7").orElseThrow())).isEqualTo("203.0.113.7");
    }

    @Test
    void ipv6AddressesInTheSameSlash64ShareABucket() {
        String a = ClientIp.bucketId(ClientIp.parse("2001:db8:1:2:aaaa::1").orElseThrow());
        String b = ClientIp.bucketId(ClientIp.parse("2001:db8:1:2:bbbb:cccc:dddd:eeee").orElseThrow());
        String otherNetwork = ClientIp.bucketId(ClientIp.parse("2001:db8:1:3::1").orElseThrow());

        assertThat(a).isEqualTo(b).isEqualTo("2001:db8:1:2:0:0:0:0/64");
        assertThat(otherNetwork).isNotEqualTo(a);
    }

    @Test
    void ipv4MappedIpv6IsTreatedAsIpv4() {
        assertThat(ClientIp.bucketId(ClientIp.parse("::ffff:203.0.113.7").orElseThrow())).isEqualTo("203.0.113.7");
    }
}

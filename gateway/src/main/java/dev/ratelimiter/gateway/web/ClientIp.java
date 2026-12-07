package dev.ratelimiter.gateway.web;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IP parsing for rate-limit identity.
 *
 * <p>Never performs DNS: {@code new InetSocketAddress(host, port)} and {@code InetAddress.getByName}
 * resolve hostnames, so feeding them header values would let a client trigger blocking DNS
 * lookups on the event loop. Only literal IPv4/IPv6 addresses are accepted here.
 */
final class ClientIp {

    static final String UNKNOWN = "unknown";

    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9a-fA-F:.]+");

    private ClientIp() {
    }

    /** Parses an IP literal; empty for anything else (hostnames, garbage, null). */
    static Optional<InetAddress> parse(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String s = value.trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        try {
            Matcher v4 = IPV4.matcher(s);
            if (v4.matches()) {
                byte[] bytes = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int octet = Integer.parseInt(v4.group(i + 1));
                    if (octet > 255) {
                        return Optional.empty();
                    }
                    bytes[i] = (byte) octet;
                }
                return Optional.of(InetAddress.getByAddress(bytes));
            }
            // A string containing ':' is always parsed by the JDK as an IPv6 literal (with or
            // without an embedded IPv4 tail) and rejected if invalid; it is never looked up in DNS.
            if (s.contains(":") && IPV6_CHARS.matcher(s).matches()) {
                return Optional.of(InetAddress.getByName(s));
            }
        } catch (UnknownHostException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * The identity a bucket is keyed on. IPv4: the address. IPv6: its /64 network, because a
     * single subscriber is typically assigned a whole /64 and can rotate freely within it.
     */
    static String bucketId(InetAddress address) {
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            Arrays.fill(bytes, 8, 16, (byte) 0);
            try {
                return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e); // 16 bytes is always a valid length
            }
        }
        return address.getHostAddress();
    }
}

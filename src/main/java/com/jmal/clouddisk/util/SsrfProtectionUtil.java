package com.jmal.clouddisk.util;

import okhttp3.HttpUrl;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

public final class SsrfProtectionUtil {

    private static final Pattern LEGACY_IPV4 = Pattern.compile("(?:[0-9]+|0x[0-9a-f]+)(?:\\.(?:[0-9]+|0x[0-9a-f]+)){0,3}\\.?");
    private static final List<Subnet> BLOCKED_IPV4 = subnets(
            "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
            "192.0.0.0/24", "192.0.2.0/24", "192.31.196.0/24", "192.52.193.0/24", "192.88.99.0/24",
            "192.168.0.0/16", "192.175.48.0/24", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24",
            "224.0.0.0/4", "240.0.0.0/4");
    private static final Subnet GLOBAL_UNICAST_IPV6 = Subnet.parse("2000::/3");
    private static final List<Subnet> BLOCKED_IPV6 = subnets(
            "2001::/23", "2001:db8::/32", "2002::/16", "2620:4f:8000::/48", "3ffe::/16", "3fff::/20");

    private SsrfProtectionUtil() {
    }

    public static HttpUrl parseUrl(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            String uriHost = uri.getHost();
            if (uriHost == null || uri.getRawUserInfo() != null || uriHost.contains("%")
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw new IllegalArgumentException();
            }

            // Validate numeric hosts here because OkHttp can bypass its DNS hook for IP literals.
            HttpUrl url = HttpUrl.get(uri.toASCIIString());
            String host = url.host();
            if (uriHost.startsWith("[") && host.indexOf(':') < 0) {
                throw new IllegalArgumentException();
            }
            if (host.indexOf(':') >= 0 || host.chars().allMatch(c -> c == '.' || (c >= '0' && c <= '9'))) {
                InetAddress address = InetAddress.ofLiteral(host);
                if (address instanceof Inet4Address && !host.equals(address.getHostAddress())) {
                    throw new IllegalArgumentException();
                }
                requirePublicAddress(address);
            } else if (LEGACY_IPV4.matcher(host).matches()) {
                throw new IllegalArgumentException();
            }
            return url;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    public static void requirePublicAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        boolean allowed = switch (address) {
            case Inet4Address ignored -> BLOCKED_IPV4.stream().noneMatch(subnet -> subnet.contains(bytes));
            case Inet6Address ipv6 -> ipv6.getScopeId() == 0 && ipv6.getScopedInterface() == null
                    && GLOBAL_UNICAST_IPV6.contains(bytes)
                    && BLOCKED_IPV6.stream().noneMatch(subnet -> subnet.contains(bytes));
            default -> false;
        };
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private static List<Subnet> subnets(String... cidrs) {
        return Arrays.stream(cidrs).map(Subnet::parse).toList();
    }

    private record Subnet(byte[] network, int prefixLength) {
        private static Subnet parse(String cidr) {
            int slash = cidr.indexOf('/');
            return new Subnet(InetAddress.ofLiteral(cidr.substring(0, slash)).getAddress(),
                    Integer.parseInt(cidr.substring(slash + 1)));
        }

        private boolean contains(byte[] address) {
            int wholeBytes = prefixLength / Byte.SIZE;
            int remainingBits = prefixLength % Byte.SIZE;
            return Arrays.equals(network, 0, wholeBytes, address, 0, wholeBytes)
                    && (remainingBits == 0 || ((network[wholeBytes] ^ address[wholeBytes]) & 0xff) >>> (8 - remainingBits) == 0);
        }
    }
}

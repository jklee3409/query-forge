package io.queryforge.backend.admin.corpus.source.service;

import io.queryforge.backend.admin.corpus.source.gateway.HostAddressResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

/**
 * 등록할 주소가 공개된 http(s) 주소인지 확인한다. 이름이 가리키는 IP는 나중에 바뀔 수 있으므로
 * 수집기가 접속 직전에 같은 검사를 다시 한다({@code pipeline/collectors/guarded_fetch.py}).
 */
@Component
@RequiredArgsConstructor
class SourceAddressPolicy {

    private final HostAddressResolver resolver;

    URI requirePublicAddress(String value, String field) {
        URI uri;
        try {
            uri = new URI(value.trim()).normalize();
        } catch (URISyntaxException exception) {
            throw new IllegalArgumentException(field + " 주소 형식이 올바르지 않습니다.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException(field + "는 http 또는 https 주소여야 합니다.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(field + "에 사용자 이름이나 비밀번호를 넣을 수 없습니다.");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException(field + "에 호스트가 없습니다.");
        }
        List<InetAddress> addresses;
        try {
            addresses = resolver.resolve(uri.getHost());
        } catch (UnknownHostException exception) {
            throw new IllegalArgumentException(field + "의 호스트를 찾을 수 없습니다: " + uri.getHost());
        }
        if (addresses.isEmpty() || !addresses.stream().allMatch(SourceAddressPolicy::isPublic)) {
            throw new IllegalArgumentException(field + "가 내부망 주소를 가리켜 등록할 수 없습니다: " + uri.getHost());
        }
        return uri;
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 0xFF;
        int second = bytes[1] & 0xFF;
        int third = bytes[2] & 0xFF;
        if (address instanceof Inet4Address) {
            return first != 0
                    && first < 240
                    && !(first == 100 && second >= 64 && second < 128)
                    && !(first == 192 && second == 0 && (third == 0 || third == 2))
                    && !(first == 198 && (second == 18 || second == 19))
                    && !(first == 198 && second == 51 && third == 100)
                    && !(first == 203 && second == 0 && third == 113);
        }
        // 공개 IPv6는 2000::/3뿐이다. 그 안의 6to4(2002::)와 2001:0000–01ff, 2001:db8은 다른 주소를 담거나 문서용이다.
        return (first & 0xE0) == 0x20
                && !(first == 0x20 && second == 0x02)
                && !(first == 0x20 && second == 0x01 && (third < 0x02 || (third == 0x0D && (bytes[3] & 0xFF) == 0xB8)));
    }
}

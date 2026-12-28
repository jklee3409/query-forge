package io.queryforge.backend.admin.corpus.source.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class SourceAddressPolicyTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "127.0.0.1", "10.0.0.5", "172.16.3.4", "192.168.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0",
            "224.0.0.1", "198.18.0.1", "255.255.255.255", "::1", "::", "fe80::1", "fc00::1", "fec0::1", "ff02::1",
            "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::", "2001:db8::1", "2001::1"
    })
    void refusesInternalAndReservedAddresses(String address) throws Exception {
        assertThat(SourceAddressPolicy.isPublic(InetAddress.getByName(address))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"93.184.216.34", "172.32.0.1", "100.128.0.1", "2606:4700::6810:85e5", "2001:4860:4860::8888"})
    void acceptsPublicAddresses(String address) throws Exception {
        assertThat(SourceAddressPolicy.isPublic(InetAddress.getByName(address))).isTrue();
    }

    @Test
    void refusesANameThatAlsoPointsInside() {
        var policy = new SourceAddressPolicy(host -> List.of(
                InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1")));

        assertThatIllegalArgumentException()
                .isThrownBy(() -> policy.requirePublicAddress("https://mixed.example.com/", "url"))
                .withMessageContaining("내부망");
    }

    @Test
    void explainsThatTheHostIsUnknown() {
        var policy = new SourceAddressPolicy(host -> {
            throw new UnknownHostException(host);
        });

        assertThatIllegalArgumentException()
                .isThrownBy(() -> policy.requirePublicAddress("https://missing.example.com/", "url"))
                .withMessageContaining("찾을 수 없습니다");
    }
}

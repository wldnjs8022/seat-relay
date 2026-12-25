package com.seatrelay.service;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.stream.Stream;

/**
 * {@link #NAME}을 물으면 오래도록 답하지 않는 이름 서버. 다른 이름은 JVM이 하던 대로 찾는다. JVM은 이런 것을 META-INF/services에서 찾아 쓴다.
 */
public final class SilentNameServer extends InetAddressResolverProvider {

    static final String NAME = "never-answered.invalid";

    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver usual = configuration.builtinResolver();
        return new InetAddressResolver() {

            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                if (host.equals(NAME)) {
                    CarrierTest.sleep(Carrier.PATIENCE.multipliedBy(3));
                    throw new UnknownHostException(host);
                }
                return usual.lookupByName(host, policy);
            }

            @Override
            public String lookupByAddress(byte[] address) throws UnknownHostException {
                return usual.lookupByAddress(address);
            }
        };
    }

    @Override
    public String name() {
        return "silent";
    }
}
